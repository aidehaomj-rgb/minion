package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;

import static org.junit.Assert.*;

/**
 * P0-3 功能 B：人工确认卡不进窗口。走真实的 BrowserDanger.guard（危险点击、表单提交的把关）和它那张名字叫
 * BrowserAction、参数为空的确认卡，窗口开关打开、名单里写着 BrowserAction 时，卡照样每次都弹。
 */
public class BrowserApprovalWindowCardTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private static final BrowserDanger.Hit DELETE=new BrowserDanger.Hit("删除","删除",false);
    private static final BrowserDanger.Hit SUBMIT=new BrowserDanger.Hit("提交","原生表单提交",false,true);
    private static final JsonObject CONFIRMED=JsonParser.parseString("{\"action\":\"click\",\"userConfirmed\":true}").getAsJsonObject();
    private static final String URL="http://oa.example/list",SOURCE="browser.dangerousPatterns";

    private Config windowOn() throws Exception {
        Config c=Config.load(tmp.newFolder().toPath());
        c.set("permission.window.enabled","true");
        c.set("permission.window.tools","BrowserAction, browseraction");
        return c;
    }

    /** 名字也叫 BrowserAction 的高危调用（不是确认卡：带参数） */
    private static Tool call() {
        return new Tool() {
            @Override public String name(){return "BrowserAction";}
            @Override public String description(){return "测试用：带参数的浏览器操作";}
            @Override public JsonObject schema(){return new JsonObject();}
            @Override public ToolResult execute(JsonObject args){return ToolResult.success("ok");}
            @Override public boolean isHighRisk(JsonObject args){return true;}
        };
    }

    private static JsonObject json(String text){return JsonParser.parseString(text).getAsJsonObject();}

    @Test public void dangerousClickAndFormSubmitCardsAreNeverSwallowedEvenWhenBrowserActionIsListed() throws Exception {
        FakeConfirmUi ui=new FakeConfirmUi();
        ConfirmGate gate=new ConfirmGate(windowOn(),ui);
        for(int i=0;i<3;i++)BrowserDanger.guard(URL,DELETE,CONFIRMED,gate,SOURCE);
        assertEquals("危险点击的确认卡每次都弹",3,ui.asked.size());
        for(int i=0;i<2;i++)BrowserDanger.guard(URL,SUBMIT,CONFIRMED,gate,SOURCE);
        assertEquals("表单提交的卡照样弹",5,ui.asked.size());
        assertTrue("每次问到人、人同意了，才执行",ui.asked.get(4).contains("提交"));
    }

    @Test public void anApprovedBrowserActionCallCoversOnlyItsExactArgumentsNeverTheCards() throws Exception {
        FakeConfirmUi ui=new FakeConfirmUi();
        ConfirmGate gate=new ConfirmGate(windowOn(),ui);
        JsonObject enter=json("{\"action\":\"press_key\",\"key\":\"Enter\"}");
        assertTrue(gate.check(call(),enter));
        assertEquals(1,ui.asked.size());
        assertTrue(gate.check(call(),enter));
        assertEquals("参数一字不差：命中窗口",1,ui.asked.size());
        assertTrue(gate.check(call(),json("{\"action\":\"click\",\"selector\":\"#save\"}")));
        assertTrue(gate.check(call(),json("{\"action\":\"click\",\"selector\":\"#delete\"}")));
        assertEquals("selector 不同的点击各算各的",3,ui.asked.size());
        BrowserDanger.guard(URL,DELETE,CONFIRMED,gate,SOURCE);
        assertEquals("确认卡是空参数：不被同名真实调用的窗口吞掉",4,ui.asked.size());
        BrowserDanger.guard(URL,DELETE,CONFIRMED,gate,SOURCE);
        assertEquals("批准过的卡也不会开出窗口",5,ui.asked.size());
    }

    @Test public void aRejectedCardStaysRejectedUnderAWindowConfiguration() throws Exception {
        FakeConfirmUi ui=new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        ConfirmGate gate=new ConfirmGate(windowOn(),ui);
        try {
            BrowserDanger.guard(URL,DELETE,CONFIRMED,gate,SOURCE);
            fail("用户拒绝了危险点击，不该执行");
        } catch (IOException refused) {
            assertTrue(refused.getMessage(),refused.getMessage().startsWith("危险动作被拒绝"));
        }
        assertEquals(1,ui.asked.size());
    }
}
