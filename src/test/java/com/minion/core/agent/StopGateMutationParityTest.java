package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.data.DocumentTool;
import com.minion.core.tools.data.ExcelTool;
import com.minion.core.tools.dev.ProcessTool;
import org.junit.Test;
import static org.junit.Assert.*;

public class StopGateMutationParityTest {
    private static JsonObject action(String value){JsonObject o=new JsonObject();o.addProperty("action",value);return o;}
    @Test public void stopGateDelegatesToTheToolOwnedWriteSets() {
        for(String action:new String[]{"pdf_merge","pdf_split","pdf_pages","pdf_ocr","pdf_bookmarks","pdf_extract_images","pdf_redact","pdf_table",
                "docx_create","docx_replace","docx_template","docx_mail_merge","docx_compare","docx_report","docx_patch","docx_format",
                "pptx_create","pptx_report","pptx_patch","office_preview","office_convert","office_batch_convert"}) {
            assertTrue(action,DocumentTool.writeAction(action));assertFalse(action,DocumentTool.readOnlyAction(action));
            assertTrue(action,StopGate.mutationEvidence("Document",action(action)));
        }
        for(String action:new String[]{"patch_cells","reconcile","csv_chunk","write","append","merge","pivot","groupby","export","chart"}) {
            assertTrue(ExcelTool.writeAction(action));assertFalse(ExcelTool.readOnlyAction(action));
            assertTrue(StopGate.mutationEvidence("Excel",action(action)));
        }
        assertFalse(StopGate.mutationEvidence("Document",action("unknown")));
        assertFalse(StopGate.mutationEvidence("Excel",action("unknown")));
    }
    /** 会话模式下读进程输出、等结束不是对用户文件的变更，不能当完成证据；启动会话、往 stdin 写、停止仍是。
     *  StopGate 按工具自己的只读动作判，不扩 ToolExecutionGuard 的静态只读名单。 */
    @Test public void processSessionReadsAreNotMutationEvidenceWhileStartsAndWritesAre() {
        for(String action:new String[]{"session_read","session_output","session_wait","session_status","list","status","output","wait"}) {
            assertTrue(action,ProcessTool.readOnlyAction(action));
            assertFalse(action,StopGate.mutationEvidence("Process",action(action)));
        }
        for(String action:new String[]{"session_start","session_write","write_stdin","session_stop","start","stop","clean"}) {
            assertFalse(action,ProcessTool.readOnlyAction(action));
            assertTrue(action,StopGate.mutationEvidence("Process",action(action)));
        }
        assertFalse("action 大小写不影响",StopGate.mutationEvidence("Process",action("SESSION_READ")));
        assertTrue("不带 action 的调用照旧算变更（证明不了它只读）",StopGate.mutationEvidence("Process",new JsonObject()));
        assertTrue(StopGate.mutationEvidence("Process",null));

        // 目标要求有变更（生成报告）。核验器说完成、证据指向一次成功的读进程输出：这张回执撑不起「已完成」；
        // 同样的目标、证据指向启动会话的回执就可以
        JsonObject read=new JsonObject();read.addProperty("action","session_read");
        StopGate.Snapshot onlyRead=new StopGate.Snapshot("task","生成报告",java.util.Collections.emptyList(),new JsonObject(),
                java.util.Collections.singletonList(new StopGate.Receipt("tool:read","Process",read.toString(),com.minion.core.tools.ToolResult.success("输出内容"))),
                "报告已生成。","");
        assertEquals("continue",StopGate.parse(onlyRead,result(onlyRead,"completed","task","tool:read").toString()).status);
        JsonObject start=new JsonObject();start.addProperty("action","session_start");
        StopGate.Snapshot started=new StopGate.Snapshot("task","生成报告",java.util.Collections.emptyList(),new JsonObject(),
                java.util.Collections.singletonList(new StopGate.Receipt("tool:run","Process",start.toString(),com.minion.core.tools.ToolResult.success("已启动"))),
                "报告已生成。","");
        assertEquals("completed",StopGate.parse(started,result(started,"completed","task","tool:run").toString()).status);
    }

    private static JsonObject result(StopGate.Snapshot s,String status,String kind,String ref) {
        JsonObject o=new JsonObject();o.addProperty("taskId",s.id);o.addProperty("ticket",s.ticket);o.addProperty("version",s.version);
        o.addProperty("status",status);o.addProperty("kind",kind);o.addProperty("reason","目标核验结果");o.addProperty("nextStep","核对文件");
        JsonArray evidence=new JsonArray();if(ref!=null)evidence.add(ref);o.add("evidence",evidence);return o;
    }
    @Test public void nonScalarActionIsNeverMutationProof() {
        JsonObject args=new JsonObject();JsonArray one=new JsonArray();one.add("write");args.add("action",one);
        assertFalse(StopGate.mutationEvidence("Excel",args));
        assertFalse(StopGate.mutationEvidence("Document",args));
    }
}
