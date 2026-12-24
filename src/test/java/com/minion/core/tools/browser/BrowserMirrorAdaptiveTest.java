package com.minion.core.tools.browser;
import org.junit.Test;
import static org.junit.Assert.*;
public class BrowserMirrorAdaptiveTest {
 private BrowserMirror mirror(){ return new BrowserMirror(new BrowserMirror.Source(){public String browserEndpoint(){return null;} public String targetId(){return "";} public boolean screencastEnabled(){return false;}}, new BrowserMirror.Listener(){public void frame(byte[]a,int b,int c,int d,int e){} public void status(String s,boolean c){} public void target(String t){}},2); }
 @Test public void activityEnablesTarget(){ BrowserMirror m=mirror(); m.setAdaptiveSuppliers(()->true,()->15,()->3000L); m.onAgentActivity(1000); assertEquals(1,m.desiredEveryNth(1500)); assertEquals(15,m.desiredMaxFps(1500)); }
 @Test public void holdExpires(){ BrowserMirror m=mirror(); m.onAgentActivity(1000); assertEquals(1,m.desiredEveryNth(3999)); assertEquals(2,m.desiredEveryNth(4001)); }
 @Test public void disabledStaysBaseline(){ BrowserMirror m=mirror(); m.setAdaptiveSuppliers(()->false,()->15,()->3000L); m.onAgentActivity(1000); m.applyAdaptiveTick(1500); assertEquals(2,m.appliedEveryNth()); assertEquals(2,m.appliedMaxFps()); }
}
