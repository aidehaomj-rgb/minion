package com.minion.core.tools.python;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.nio.file.Files;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.nio.file.Path;
import static org.junit.Assert.*;

public class PythonToolTest {
    @Test public void condaDllDirectories_arePrependedToChildPath() throws Exception {
        java.nio.file.Path root = tmp.newFolder("Anaconda3").toPath();
        Files.createDirectories(root.resolve("DLLs"));
        Files.createDirectories(root.resolve("Library/bin"));
        Files.createDirectories(root.resolve("Scripts"));
        Map<String,String> env = new HashMap<String,String>();
        env.put("PATH", "C:\\Windows");
        env.put("PYTHONPYCACHEPREFIX", "C:\\host-global-pycache");
        PythonRuntime.configurePythonEnvironment(env, root.resolve("python.exe"));
        assertFalse("项目 Python 不应继承宿主的全局字节码重定向", env.containsKey("PYTHONPYCACHEPREFIX"));
        String path = env.get("PATH");
        assertTrue(path.contains(root.resolve("DLLs").toString()));
        assertTrue(path.contains(root.resolve("Library/bin").toString()));
        assertTrue(path.endsWith("C:\\Windows"));
    }
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

	@Test public void configuredExecutableIsResolved() throws Exception {
		Path fake=tmp.newFile("python.exe").toPath();
		assertEquals(fake.toAbsolutePath().normalize(),new PythonRuntime(fake.toString()).resolve());
	}

	/** 本机实测（2026-11-29）：Python 装在 python.org 默认位置、不在 PATH 上，工具报'未找到 Python'，
	 *  模型只能退回去用 sed/grep 抠网页。默认位置要能探测到，多个版本取最高的，缺解释器的目录跳过。 */
	@Test public void pythonOrgDefaultInstalls_areFoundNewestFirst() throws Exception {
		Path local=tmp.newFolder("Local").toPath(), programs=tmp.newFolder("ProgramFiles").toPath();
		Path v39=local.resolve("Programs").resolve("Python39"), v310=local.resolve("Programs").resolve("Python310");
		Path v312=programs.resolve("Python312"), empty=programs.resolve("Python313"), launcher=local.resolve("Programs").resolve("Python").resolve("Launcher");
		for(Path dir:Arrays.asList(v39,v310,v312)) { Files.createDirectories(dir); Files.createFile(dir.resolve("python.exe")); }
		Files.createDirectories(empty); Files.createDirectories(launcher); Files.createFile(launcher.resolve("py.exe"));
		assertEquals(Arrays.asList(v312.resolve("python.exe").toString(),v310.resolve("python.exe").toString(),v39.resolve("python.exe").toString()),
				PythonRuntime.pythonOrgInstalls(local.toString(),programs.toString()));
		assertTrue(PythonRuntime.pythonOrgInstalls(null,null).isEmpty());
		assertTrue(PythonRuntime.pythonOrgInstalls(local.resolve("missing").toString(),"").isEmpty());
	}

	/** 记住的解释器被卸载后不能一直返回失效路径：重新探测，找不到就报未配置 */
	@Test public void removedInterpreter_isNotServedForever() throws Exception {
		Path fake=tmp.newFile("gone.exe").toPath();
		PythonRuntime runtime=new PythonRuntime(fake.toString());
		assertEquals(fake.toAbsolutePath().normalize(),runtime.require());
		Files.delete(fake);
		Path got=null; IOException err=null;
		try { got=runtime.require(); } catch(IOException e) { err=e; }
		if(err!=null) assertTrue(err.getMessage().contains("python.path"));
		else assertTrue(String.valueOf(got),!got.equals(fake.toAbsolutePath().normalize())&&Files.isRegularFile(got));
	}

    @Test public void runCodeAndStatus_withTestPython() throws Exception {
        String exe=System.getProperty("minion.test.python",""); Assume.assumeTrue(Files.isRegularFile(java.nio.file.Paths.get(exe)));
        PythonTool tool=new PythonTool(new Workspace(tmp.getRoot().getPath()),new PythonRuntime(exe));
        JsonObject status=new JsonObject();status.addProperty("action","status");
        assertTrue(tool.execute(status).ok);
        JsonObject run=new JsonObject();run.addProperty("action","run_code");run.addProperty("code","print('中文-ok')");
        ToolResult result=tool.execute(run);assertTrue(result.output,result.ok);assertTrue(result.output.contains("中文-ok"));
    }

    @Test public void nonInteractiveRunCodeIsHighRiskByDefault(){
        JsonObject run=new JsonObject();run.addProperty("action","run_code");run.addProperty("code","from pathlib import Path; Path('x').write_text('x')");
        boolean highRisk=com.minion.core.tools.confirm.ConfirmGate.nonInteractive(
                ()->new PythonTool(null,null).isHighRisk(run));
        assertTrue("后台任意run_code默认必须走拒绝，不能靠危险子串白名单放行",highRisk);
    }

    @Test public void nonInteractiveRunCodeOptInStillKeepsInteractiveAndDangerousChecks(){
        JsonObject run=new JsonObject();run.addProperty("action","run_code");run.addProperty("code","print('analysis')");
        PythonTool optIn=new PythonTool(null,null,true);
        assertFalse("显式opt-in后才恢复非交互分析通道",com.minion.core.tools.confirm.ConfirmGate.nonInteractive(()->optIn.isHighRisk(run)));
        assertTrue("交互执行仍必须确认",optIn.isHighRisk(run));
        JsonObject dangerous=run.deepCopy();dangerous.addProperty("code","import subprocess; subprocess.run(['x'])");
        assertTrue("危险子串在非交互opt-in下仍拒绝",com.minion.core.tools.confirm.ConfirmGate.nonInteractive(()->optIn.isHighRisk(dangerous)));
    }
}
