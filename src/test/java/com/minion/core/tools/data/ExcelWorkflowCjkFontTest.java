package com.minion.core.tools.data;

import com.minion.core.tools.python.PythonRuntime;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.Assert.*;

public class ExcelWorkflowCjkFontTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    @Test public void chartConfiguresSystemCjkFontsAndMinusSign() throws Exception {
        Path source=java.nio.file.Paths.get("src/resource/workflows/excel_workflow.py");String text=new String(Files.readAllBytes(source),StandardCharsets.UTF_8);
        int start=text.indexOf("def _configure_cjk_font():"),end=text.indexOf("\ndef cols(name):",start);
        assertTrue(start>=0&&end>start);String function=text.substring(start,end);
        String fake="import sys, types, os\nclass FM:\n def addfont(self,p): pass\nclass FP:\n def __init__(self,fname): self.fname=fname\n def get_name(self): return 'Detected CJK'\nfm=types.ModuleType('matplotlib.font_manager'); fm.fontManager=FM(); fm.FontProperties=FP\nmatplotlib=types.ModuleType('matplotlib'); matplotlib.rcParams={}\nsys.modules['matplotlib']=matplotlib; sys.modules['matplotlib.font_manager']=fm\n"
                +function+"\n_configure_cjk_font()\nassert matplotlib.rcParams['axes.unicode_minus'] is False\nassert 'Microsoft YaHei' in matplotlib.rcParams['font.sans-serif']\nprint('CJK_OK')\n";
        PythonRuntime runtime=new PythonRuntime("");PythonRuntime.RunResult result;
        try {result=runtime.runCode(fake,tmp.getRoot().toPath(),20);}
        catch(java.io.IOException unavailable){org.junit.Assume.assumeNoException("本机无 Python",unavailable);return;}
        assertTrue(result.output,result.ok());assertTrue(result.output.contains("CJK_OK"));
        assertTrue(text.substring(end).contains("_configure_cjk_font()"));
    }
}
