package com.minion.core.config;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/** P0-3 功能 B：会话短时审批窗口的四个配置键。出厂关闭、名单为空；TTL 和次数夹在安全范围内。 */
public class PermissionWindowConfigTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private Config config(String... settings) throws Exception {
        Config c=Config.load(tmp.newFolder().toPath());
        for(int i=0;i<settings.length;i+=2)c.set(settings[i],settings[i+1]);
        return c;
    }

    @Test public void factoryDefaultsKeepTheWindowOffWithAnEmptyList() throws Exception {
        Config defaults=config();
        assertFalse(defaults.permissionWindowEnabled());
        assertEquals("",defaults.permissionWindowTools());
        assertEquals(300000L,defaults.permissionWindowTtlMs());
        assertEquals(20,defaults.permissionWindowMaxUses());
        assertTrue(config("permission.window.enabled","true").permissionWindowEnabled());
        assertEquals("IntranetQuery, BrowserAction",config("permission.window.tools","  IntranetQuery, BrowserAction  ").permissionWindowTools());
    }

    @Test public void ttlAndMaxUsesAreClampedToTheSafeRange() throws Exception {
        assertEquals(100L,config("permission.window.ttlMs","1").permissionWindowTtlMs());
        assertEquals(100L,config("permission.window.ttlMs","0").permissionWindowTtlMs());
        assertEquals(100L,config("permission.window.ttlMs","-5").permissionWindowTtlMs());
        assertEquals(150L,config("permission.window.ttlMs","150").permissionWindowTtlMs());
        assertEquals(1800000L,config("permission.window.ttlMs","99999999999").permissionWindowTtlMs());
        assertEquals(300000L,config("permission.window.ttlMs","abc").permissionWindowTtlMs());
        assertEquals(1,config("permission.window.maxUses","0").permissionWindowMaxUses());
        assertEquals(1,config("permission.window.maxUses","-1").permissionWindowMaxUses());
        assertEquals(7,config("permission.window.maxUses","7").permissionWindowMaxUses());
        assertEquals(200,config("permission.window.maxUses","100000").permissionWindowMaxUses());
        assertEquals(20,config("permission.window.maxUses","x").permissionWindowMaxUses());
    }
}
