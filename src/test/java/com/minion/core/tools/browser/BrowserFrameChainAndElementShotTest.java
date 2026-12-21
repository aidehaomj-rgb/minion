package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import javax.imageio.ImageIO;
import static org.junit.Assert.*;

public class BrowserFrameChainAndElementShotTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    @Test public void documentScriptWalksEachUniqueFrameWithoutTopLevelFallback() {
        String script=BrowserReliability.documentScript("#one >> .child >> frame[name=deep]");
        assertTrue(script.contains("deepQueryAll(d,\"#one\")"));assertTrue(script.contains("deepQueryAll(d,\".child\")"));
        assertTrue(script.contains(BrowserReliability.js("frame[name=deep]")));
        for(int i=0;i<3;i++)assertTrue(script.contains("ff"+i+"="));
        assertEquals(3,count(script,"禁止回退顶层"));
        try {BrowserReliability.documentScript("a >>");fail("empty chain segment must fail");}catch(IllegalArgumentException expected){}
        StringBuilder deep=new StringBuilder("f0");for(int i=1;i<9;i++)deep.append(" >> f").append(i);
        try {BrowserReliability.documentScript(deep.toString());fail("more than 8 frames must fail");}catch(IllegalArgumentException expected){}
    }
    @Test public void elementArgumentsAreValidatedBeforeAnyBrowserCall() {
        JsonObject args=new JsonObject();args.addProperty("selector","#x");args.addProperty("fullPage",true);
        assertTrue(BrowserScreenshotTool.validateElementArgs(args).contains("互斥"));
        args.addProperty("fullPage",false);args.addProperty("ref","e1");assertTrue(BrowserScreenshotTool.validateElementArgs(args).contains("只能"));
        args.remove("selector");assertTrue(BrowserScreenshotTool.validateElementArgs(args).contains("expectedVersion"));
        args.addProperty("expectedVersion","ax-1");assertNull(BrowserScreenshotTool.validateElementArgs(args));
        JsonArray nonScalar=new JsonArray();nonScalar.add("e1");args.add("ref",nonScalar);assertTrue(BrowserScreenshotTool.validateElementArgs(args).contains("标量"));
    }
    @Test public void selectorScreenshotUsesOneDirectClipCaptureWithoutVisualObservation() throws Exception {
        final class Cdp extends CdpClient {
            int captures;JsonObject clip;String releasedGroup;
            Cdp(){super(50,50);}@Override public boolean isConnected(){return true;}
            @Override public JsonObject command(String sessionId,String method,JsonObject params){
                if("Runtime.evaluate".equals(method)){
                    if(params.get("expression").getAsString().contains("window.scrollX")) {
                        JsonObject point=new JsonObject();point.addProperty("x",30);point.addProperty("y",40);
                        JsonObject value=new JsonObject();value.add("value",point);JsonObject out=new JsonObject();out.add("result",value);return out;
                    }
                    JsonObject value=new JsonObject();value.addProperty("objectId","node-1");JsonObject out=new JsonObject();out.add("result",value);return out;
                }
                if("Runtime.releaseObjectGroup".equals(method)){releasedGroup=params.get("objectGroup").getAsString();return new JsonObject();}
                if("DOM.getContentQuads".equals(method)){JsonArray q=new JsonArray();for(double n:new double[]{10,20,110,20,110,70,10,70})q.add(n);JsonArray all=new JsonArray();all.add(q);JsonObject out=new JsonObject();out.add("quads",all);return out;}
                if("Page.captureScreenshot".equals(method)){captures++;clip=params.getAsJsonObject("clip");JsonObject out=new JsonObject();out.addProperty("data",png());return out;}
                return new JsonObject();
            }
        }
        Cdp cdp=new Cdp();BrowserSession session=new BrowserSession(new ChromeLauncher("",1,tmp.getRoot().toPath(),false,50),cdp);
        JsonObject args=new JsonObject();args.addProperty("selector","#target");
        BrowserVisual.Capture capture=session.visualScreenshot(tmp.getRoot().toPath().resolve("element.png").toString(),false,args);
        assertEquals(1,cdp.captures);assertNotNull(cdp.clip);assertEquals(100,cdp.clip.get("width").getAsInt());assertEquals(50,cdp.clip.get("height").getAsInt());
        assertEquals("getContentQuads 视口坐标必须叠加页面滚动",40,cdp.clip.get("x").getAsInt());assertEquals(60,cdp.clip.get("y").getAsInt());
        assertTrue(cdp.releasedGroup.startsWith("minion-element-shot-"));
        assertTrue(capture.caption.contains("没有可执行视觉观察"));assertTrue(tmp.getRoot().toPath().resolve("element.png").toFile().isFile());
    }
    private static String png() {
        try {java.awt.image.BufferedImage image=new java.awt.image.BufferedImage(2,2,java.awt.image.BufferedImage.TYPE_INT_RGB);ByteArrayOutputStream out=new ByteArrayOutputStream();ImageIO.write(image,"png",out);return Base64.getEncoder().encodeToString(out.toByteArray());}
        catch(java.io.IOException impossible){throw new AssertionError(impossible);}
    }
    private static int count(String text,String part){int n=0,at=0;while((at=text.indexOf(part,at))>=0){n++;at+=part.length();}return n;}
}
