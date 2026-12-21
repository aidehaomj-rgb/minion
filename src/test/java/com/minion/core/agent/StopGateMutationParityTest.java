package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.data.DocumentTool;
import com.minion.core.tools.data.ExcelTool;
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
    @Test public void nonScalarActionIsNeverMutationProof() {
        JsonObject args=new JsonObject();JsonArray one=new JsonArray();one.add("write");args.add("action",one);
        assertFalse(StopGate.mutationEvidence("Excel",args));
        assertFalse(StopGate.mutationEvidence("Document",args));
    }
}
