package com.minion.core.tools.ssh;

import org.junit.Test;
import static org.junit.Assert.*;

public class SshReadOnlyGuardTest {
    @Test public void permitsCommonInspectionCommands() {
        for (String command : new String[]{"df -h", "free -m", "tail -n 50 /var/log/messages",
                "systemctl status sshd", "ip addr show", "find /var/log -name *.log"})
            assertTrue(command, SshReadOnlyGuard.validate(command).isEmpty());
    }
    @Test public void rejectsShellCompositionAndWrites() {
        for (String command : new String[]{"cat /etc/hosts; reboot", "df > /tmp/x", "echo $(whoami)",
                "ls\nrm -rf /\necho ok", "ls\r\nreboot",
                "hostnamectl set-hostname hacked", "ip netns exec ns1 reboot", "ip -batch /tmp/x",
                "find /tmp -fls /tmp/out",
                "find /tmp -delete", "find /tmp '-delete'", "find /tmp -exec rm {} ;", "systemctl restart sshd",
                "ip addr add 10.0.0.1/24 dev eth0", "journalctl --vacuum-size=1G", "rm -rf /tmp/x"})
            assertFalse(command, SshReadOnlyGuard.validate(command).isEmpty());
        assertTrue("hostnamectl status", SshReadOnlyGuard.validate("hostnamectl status").isEmpty());
    }
    @Test public void readOnlyRejectionPrecedesConnection() throws Exception {
        java.nio.file.Path work = java.nio.file.Files.createTempDirectory("ssh-readonly");
        com.minion.core.tools.Workspace workspace = new com.minion.core.tools.Workspace(work.toString());
        com.minion.core.tools.plugin.ToolContext context = new com.minion.core.tools.plugin.ToolContext(
                workspace, work.resolve("skills").toString(), null, null);
        SshConfig config = new SshConfig();
        config.connections.add(new SshConnection("bad", "127.0.0.1", 1, "u", "p", "", ""));
        config.current = "bad";
        com.google.gson.JsonObject args = new com.google.gson.JsonObject();
        args.addProperty("command", "df -h > /tmp/report"); args.addProperty("readOnly", true);
        com.minion.core.tools.ToolResult result = new SshExecTool(config, context, new SshExecutor()).execute(args);
        assertFalse(result.ok); assertTrue(result.noSideEffect); assertTrue(result.output.contains("未发送远端"));
    }
}
