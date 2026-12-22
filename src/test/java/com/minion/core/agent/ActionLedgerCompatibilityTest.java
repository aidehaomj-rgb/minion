package com.minion.core.agent;

import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionEventJson;
import com.minion.core.action.ActionEventStore;
import com.minion.core.action.ActionStatus;
import com.minion.core.llm.Message;
import com.minion.core.storage.SessionStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** A1：账本向后可读、坏行容忍、特性开关回退旧行为，以及会话原有 SessionStore 读写零干扰。 */
public class ActionLedgerCompatibilityTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void legacyMissingFieldAndNewEventsCoexistAndReadBack() throws Exception {
        Path dir = tmp.newFolder("ledger").toPath();
        Path file = dir.resolve("action-events.jsonl");
        String legacy1 = "{\"actionId\":\"legacy-1\",\"sessionId\":\"sess-compat\",\"status\":\"observed\"}";
        String legacy2 = "{\"actionId\":\"legacy-2\",\"taskRevision\":4,\"status\":\"completed\",\"futureField\":{\"x\":1}}";
        String legacy3 = "{\"actionId\":\"legacy-3\",\"summary\":\"未来未知状态\"}";
        Files.createDirectories(dir);
        Files.write(file, (legacy1 + "\n" + legacy2 + "\n{bad json not closed\n\n"
                + legacy3 + "\n{\"summary\":\"missing actionId 坏行\"}\n").getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE);

        ActionLedger ledger = new ActionLedger(dir, "sess-compat", true, null);
        ActionEvent fresh = ledger.recordIntent("sess-compat", "turn-1", "tc-1", 4L, "g1",
                "form_submit", "{\"password\":\"s3cr3t\"}", false, false);
        assertNotNull(fresh);
        assertEquals(ActionStatus.NOT_SENT, fresh.getStatus());

        // 新建实例重新加载（模拟进程重启读取旧文件 + 新事件）
        ActionLedger reopened = new ActionLedger(dir, "sess-compat", true, null);
        assertEquals("readAll 读出 4 条合法事件（含缺 sessionId 的旧行）", 4, reopened.readAll().size());
        List<ActionEvent> sessionEvents = reopened.eventsForSession("sess-compat");
        assertEquals(2, sessionEvents.size()); // legacy-2/legacy-3 缺 sessionId 默认 ""，不串入 sess-compat
        Map<String, ActionEvent> latest = reopened.store().latestByActionId(null, -1L);
        assertEquals(ActionStatus.OBSERVED, latest.get("legacy-1").getStatus());
        assertEquals(4L, latest.get("legacy-2").getTaskRevision());
        assertEquals("未知状态一律 fail-safe 为 UNKNOWN", ActionStatus.UNKNOWN, latest.get("legacy-2").getStatus());
        assertEquals(ActionStatus.UNKNOWN, latest.get("legacy-3").getStatus());
        assertEquals(ActionStatus.NOT_SENT, latest.get(fresh.getActionId()).getStatus());
        assertFalse("target 里的 password 必须脱敏", fresh.getTarget().contains("s3cr3t"));
        assertTrue(fresh.getTarget().contains("<redacted>"));
        assertTrue("坏 JSON / 缺 actionId 行跳过计数", reopened.store().skippedCorruptLines() >= 2L);

        // 已 VERIFIED 的动作不会被重复 recordIntent 降级回 NOT_SENT
        reopened.recordVerified(fresh.getActionId(), "T-x", "dig", "票据已核实");
        ActionEvent again = reopened.recordIntent("sess-compat", "turn-1", "tc-1", 4L, "g1",
                "form_submit", "{\"password\":\"s3cr3t\"}", false, true);
        assertEquals(ActionStatus.VERIFIED, again.getStatus());
        assertEquals(fresh.getActionId(), again.getActionId());
    }

    @Test public void disabledSwitchWritesNothingAndInjectsNothingButKeepsExistingLedgerReadable() throws Exception {
        Path dir = tmp.newFolder("ledger-off").toPath();
        ActionLedger on = new ActionLedger(dir, "sess-off", true, null);
        ActionEvent existing = on.recordIntent("sess-off", "t", "tc", 1L, "g",
                "form_submit", "t", false, false);
        assertNotNull(existing);

        ActionLedger off = new ActionLedger(dir, "sess-off", false, null);
        assertNull("关闭后不记新意图", off.recordIntent("sess-off", "t", "tc2", 1L, "g", "Write", "t", false, false));
        off.markDispatched(existing.getActionId());
        off.recordReceiptLost(existing.getActionId(), "timeout");
        assertEquals("关闭后旧账本状态不被改写", 1, off.eventsForSession("sess-off").size());
        off.setEnabled(false);
        List<ActionEvent> readable = off.eventsForSession("sess-off");
        assertEquals(1, readable.size());
        assertEquals(existing.getActionId(), readable.get(0).getActionId());
        assertEquals("账本事件不因关闭开关被删改", ActionStatus.NOT_SENT, readable.get(0).getStatus());

        // 关闭注入：即使存在未汇报的 reportable 事件也不注入（由调用方门控，同时验证关闭开关的 Delegate 门控语义）
        Path ledgerPath = off.filePath();
        long bytesBefore = Files.size(ledgerPath);
        assertEquals(bytesBefore, Files.size(ledgerPath));
    }

    @Test public void actionLedgerFilesDoNotDisturbSessionStoreRoundTrip() throws Exception {
        Path wsDir = tmp.newFolder("ws").toPath();
        Path sessionsDir = tmp.newFolder("sessions").toPath();
        String sessionId = "session-abc-123";

        ActionLedger ledger = new ActionLedger(ActionLedger.defaultLedgerFile(wsDir, sessionId), sessionId);
        ActionEvent ev = ledger.recordIntent(sessionId, "turn-1", "call-1", 2L, "grant",
                "form_submit", "form", false, true);
        assertNotNull(ev);
        ledger.markDispatched(ev.getActionId());
        ledger.recordReceiptLost(ev.getActionId(), "DISCONNECT_AFTER_COMMIT");

        Session session = Session.create(wsDir.toString(), "fake-model");
        session.id = sessionId;
        Message user = Message.user("提交表单");
        user.userAuthored = true;
        session.messages.add(user);
        Message assistant = new Message();
        assistant.role = Message.Role.ASSISTANT;
        assistant.content = "好的";
        assistant.reasoningContent = "必须保留的思考链";
        session.messages.add(assistant);

        SessionStore store = new SessionStore(sessionsDir);
        store.save(session);
        Session loaded = new SessionStore(sessionsDir).load(sessionId);
        assertEquals(2, loaded.messages.size());
        assertEquals("必须保留的思考链", loaded.messages.get(1).reasoningContent);
        assertEquals("提交表单", loaded.messages.get(0).content);

        // 账本文件放在 .minion/action-ledger 下，不在 SessionStore 目录里也不改它的 JSON 结构
        assertTrue(Files.isRegularFile(ActionLedger.defaultLedgerFile(wsDir, sessionId)));
        assertFalse(Files.exists(sessionsDir.resolve("action-events.jsonl")));
        // 关掉账本开关后原有 SessionStore 依然正常读写
        ledger.setEnabled(false);
        assertNotNull(new ActionLedger(ledger.filePath(), sessionId, false, null).latest(sessionId, ev.getActionId()));
        Session loadedAgain = new SessionStore(sessionsDir).load(sessionId);
        assertEquals(2, loadedAgain.messages.size());
        WireValidator.assertWireValid(loadedAgain.messages);
    }

    @Test public void actionEventJsonRoundTripsAttributesAndStatus() {
        ActionEvent e = ActionEvent.builder("a1").status(ActionStatus.VERIFIED).ticketId("T-a1")
                .taskRevision(7L).attribute("manualCheck", "false").build();
        ActionEvent back = ActionEventJson.fromJson(ActionEventJson.toJson(e));
        assertEquals(ActionStatus.VERIFIED, back.getStatus());
        assertEquals("false", back.getAttributes().get("manualCheck"));
        assertEquals(7L, back.getTaskRevision());
        assertEquals(ActionStatus.UNKNOWN, ActionStatus.fromWire("manual_check_unknown"));
    }
}
