package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.Tool;
import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.*;

public class BrowserSafetyContractTest {
    private static JsonObject args(String action) {
        JsonObject args = new JsonObject(); args.addProperty("action", action); return args;
    }

    @Test public void arbitraryEvaluationIsAlwaysHighRisk() {
        Tool eval = new BrowserEvalTool(com.minion.core.tools.plugin.BrowserManager.ofSession(null));
        assertTrue(eval.isHighRisk(new JsonObject()));
        JsonObject expression = new JsonObject(); expression.addProperty("expression", "document.forms[0].submit()");
        assertTrue(eval.riskDetail(expression).contains("可能点击、提交或发送数据"));
    }

    @Test public void nativeSubmitIsRecognisedEvenWithoutConfiguredDangerWords() throws Exception {
        JsonObject probe = new JsonObject();
        probe.addProperty("executed", true); probe.addProperty("text", "保存");
        probe.addProperty("hitText", ""); probe.addProperty("hitSelector", "");
        probe.addProperty("submission", true);
        BrowserDanger.Hit hit = BrowserDanger.hit(probe);
        assertNotNull(hit);
        assertTrue(hit.submission);
        assertEquals("原生表单提交", BrowserDanger.sourceOf(hit, null));
        try {
            BrowserDanger.guard("http://oa.corp/form", hit, args("click"), null);
            fail("原生提交没有 userConfirmed 时不得执行");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("危险动作未执行"));
        }
    }

    @Test public void uploadAndImplicitEnterSubmissionUseTheCommonPermissionGate() {
        BrowserActionTool tool = new BrowserActionTool((BrowserSession) null);
        assertTrue(tool.isHighRisk(args("upload")));
        JsonObject enter = args("press_key"); enter.addProperty("key", "Enter");
        assertTrue(tool.isHighRisk(enter));
        JsonObject tab = args("press_key"); tab.addProperty("key", "Tab");
        assertFalse(tool.isHighRisk(tab));
        assertFalse(tool.isHighRisk(args("click")));
    }
}
