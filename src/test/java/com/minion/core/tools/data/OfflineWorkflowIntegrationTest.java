package com.minion.core.tools.data;
import com.minion.core.tools.*;
import com.minion.core.tools.python.PythonRuntime;
import com.minion.core.config.Config;
import com.minion.core.tools.confirm.*;
import com.google.gson.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;

public class OfflineWorkflowIntegrationTest {
 @Rule public TemporaryFolder tmp=new TemporaryFolder();
 private PythonRuntime python;private Workspace ws;
 @Before public void setup()throws Exception{
  String exe=System.getProperty("minion.test.python","");Assume.assumeTrue("Python integration requires explicit runtime",Files.isRegularFile(Paths.get(exe)));
  python=new PythonRuntime(exe);ws=new Workspace(tmp.getRoot().toString());
  PythonRuntime.RunResult r=python.runCode("import pandas,openpyxl,docx",ws.cwd(),30);Assume.assumeTrue("missing Python data/office libraries: "+r.output,r.ok());
 }
 private void fixture(String code)throws Exception {PythonRuntime.RunResult r=python.runCode(code,ws.cwd(),30);assertTrue(r.output,r.ok());}
 private JsonObject a(String action,String... pairs){return PdfWorkflowTest.args(action,pairs);}
 @Test public void paginationTextIdsAndExactTotals()throws Exception{
  Files.write(ws.cwd().resolve("ids.csv"),("code,money\n0000123456789012345,0.1\n9001234567890123456,0.2\nNA,0.3\n").getBytes(StandardCharsets.UTF_8));
  ExcelTool t=new ExcelTool(ws,python);
  ToolResult r=t.execute(a("read","path","ids.csv","textColumns","code","offset","1","rows","1"));
  assertTrue(r.output,r.ok);assertTrue(r.output.contains("9001234567890123456"));assertFalse(r.output.contains("0000123456789012345"));assertTrue(r.output.contains("下一offset=2"));
  r=t.execute(a("validate","path","ids.csv","textColumns","code","valueColumn","money"));assertTrue(r.output,r.ok);assertTrue(r.output.contains("\"sum\": \"0.6\""));assertTrue(r.output.contains("\"blank\": 0"));
 }
 @Test public void mergeAuditExcludesBlankAndReportsDuplicateKeys()throws Exception{
  Files.write(ws.cwd().resolve("a.csv"),"code\nA\nA\nB\n\n".getBytes(StandardCharsets.UTF_8));
  Files.write(ws.cwd().resolve("b.csv"),"code\nA\nC\n".getBytes(StandardCharsets.UTF_8));
  ToolResult r=new ExcelTool(ws,python).execute(a("merge_audit","path","a.csv","otherPath","b.csv","on","code","textColumns","code"));
  assertTrue(r.output,r.ok);assertTrue(r.output.contains("\"leftDuplicateKeyRows\": 2"));assertTrue(r.output.contains("\"left_only\": 1"));assertTrue(r.output.contains("\"right_only\": 1"));
 }
 @Test public void largePagePersistsCompleteEvidenceInsteadOfSilentTruncation()throws Exception{
  String text=new String(new char[10000]).replace('\0','A')+"UNIQUE_END";
  Files.write(ws.cwd().resolve("large.csv"),("text\n"+text+"\n").getBytes(StandardCharsets.UTF_8));
  ToolResult r=new ExcelTool(ws,python).execute(a("read","path","large.csv","rows","1"));
  assertTrue(r.output,r.ok);assertTrue(r.output.contains("完整结果已落盘"));assertFalse(r.output.contains("UNIQUE_END"));
  try(java.util.stream.Stream<Path> s=Files.list(ws.cwd().resolve(".minion/tmp"))){
   Path file=s.filter(p->p.toString().endsWith(".result.txt")).findFirst().get();
   assertTrue(new String(Files.readAllBytes(file),StandardCharsets.UTF_8).contains("UNIQUE_END"));
  }
 }
 @Test public void patchPreservesSheetsStyleFormulaAndText()throws Exception{
  fixture("from openpyxl import Workbook\nfrom openpyxl.styles import Font\nw=Workbook();s=w.active;s.title='Data';s['A1']='code';s['B1']='formula';s['A2']='000123';s['A2'].font=Font(bold=True);s['B2']='=1+2';w.create_sheet('Other')['A1']='untouched';w.save('book.xlsx')");
  ExcelTool t=new ExcelTool(ws,python);ToolResult r=t.execute(a("patch_cells","path","book.xlsx","outputPath","filled.xlsx","data","[{\"sheet\":\"Data\",\"cell\":\"A2\",\"value\":\"9001234567890123456\"}]"));
  assertTrue(r.output,r.ok);
  fixture("from openpyxl import load_workbook\nw=load_workbook('filled.xlsx');assert w.sheetnames==['Data','Other'];assert w['Data']['A2'].value=='9001234567890123456';assert w['Data']['A2'].font.bold;assert w['Data']['B2'].value=='=1+2';assert w['Other']['A1'].value=='untouched';assert load_workbook('book.xlsx')['Data']['A2'].value=='000123'");
  assertFalse(t.execute(a("patch_cells","path","book.xlsx","outputPath","book.xlsx","data","[]")).ok);
 }
 @Test public void wordTemplateEvidenceStateAndPreviewFailureAreExplicit()throws Exception{
  fixture("from docx import Document\nd=Document();p=d.add_paragraph();p.add_run('{{NA').bold=True;p.add_run('ME}}');d.sections[0].header.paragraphs[0].text='{{NAME}}';d.add_table(rows=1,cols=1).cell(0,0).text='{{NAME}}';d.save('template.docx')");
  DocumentTool t=new DocumentTool(ws,python,null);
  ToolResult r=t.execute(a("docx_template","path","template.docx","outputPath","filled.docx","data","{\"fields\":{\"NAME\":\"标题\"}}"));assertTrue(r.output,r.ok);
  fixture("from docx import Document\nd=Document('filled.docx');assert d.paragraphs[0].text=='标题';assert d.paragraphs[0].runs[0].bold;assert d.sections[0].header.paragraphs[0].text=='标题';assert d.tables[0].cell(0,0).text=='标题'");
  r=t.execute(a("docx_report","path","template.docx","outputPath","report.docx","data","{\"fields\":{\"NAME\":\"报告\"},\"evidence\":[{\"id\":\"E1\",\"source\":\"a.pdf\",\"location\":\"第2页\"}],\"sections\":[{\"heading\":\"核验\",\"status\":\"原文\",\"evidenceIds\":[\"E1\"],\"paragraphs\":[\"样例证据\"]}]}"));assertTrue(r.output,r.ok);
  assertTrue(Files.exists(ws.cwd().resolve("report.docx.material-state.json")));
  r=t.execute(a("docx_validate","path","report.docx"));assertTrue(r.output,r.ok);assertTrue(r.output.contains("\"stateMatchesCurrentFile\": true"));assertTrue(r.output.contains("\"visualVerified\": false"));
  Config c=Config.load(ws.cwd());c.set("office.path","minion-nonexistent-office");
  String previous=System.getProperty("minion.preview.office.disabled");
  try{
   System.setProperty("minion.preview.office.disabled","true");
   r=new DocumentTool(ws,python,null,c,null).execute(a("office_preview","path","report.docx","outputPath","preview.pdf"));assertFalse(r.ok);assertFalse(Files.exists(ws.cwd().resolve("preview.pdf")));
  }finally{if(previous==null)System.clearProperty("minion.preview.office.disabled");else System.setProperty("minion.preview.office.disabled",previous);}
 }
 @Test public void powerPointTemplateAndTargetedPatchPreserveOtherSlides()throws Exception{
  fixture("from pptx import Presentation\np=Presentation();s=p.slides.add_slide(p.slide_layouts[0]);s.shapes.title.text='SAMPLE';p.save('template.pptx')");
  DocumentTool t=new DocumentTool(ws,python,null);
  ToolResult r=t.execute(a("pptx_report","path","template.pptx","outputPath","deck.pptx","data","{\"title\":\"季度汇报\",\"sections\":[{\"heading\":\"进展\",\"bullets\":[\"完成\"]}]}"));assertTrue(r.output,r.ok);
  fixture("from pptx import Presentation\np=Presentation('deck.pptx');assert len(p.slides)==2;assert p.slides[0].shapes.title.text=='季度汇报';assert p.slides[1].shapes.title.text=='进展'");
  fixture("from pptx import Presentation\np=Presentation()\nfor text in ['Page one','Old title','Page three']:\n s=p.slides.add_slide(p.slide_layouts[0]);s.shapes.title.text=text\np.save('original.pptx')");
  r=t.execute(a("pptx_patch","path","original.pptx","outputPath","patched.pptx","data","{\"operations\":[{\"slide\":2,\"shapeName\":\"Title 1\",\"find\":\"Old\",\"replace\":\"New\"}]}"));assertTrue(r.output,r.ok);
  fixture("from pptx import Presentation\nimport zipfile\np=Presentation('patched.pptx');assert len(p.slides)==3;assert p.slides[0].shapes.title.text=='Page one';assert p.slides[1].shapes.title.text=='New title';assert p.slides[2].shapes.title.text=='Page three'\nwith zipfile.ZipFile('original.pptx') as a,zipfile.ZipFile('patched.pptx') as b:\n assert a.read('ppt/slides/slide1.xml')==b.read('ppt/slides/slide1.xml');assert a.read('ppt/slides/slide3.xml')==b.read('ppt/slides/slide3.xml')");
  r=t.execute(a("pptx_patch","path","original.pptx","outputPath","missing.pptx","data","{\"operations\":[{\"slide\":2,\"find\":\"not-there\",\"replace\":\"x\"}]}"));assertFalse(r.ok);assertFalse(Files.exists(ws.cwd().resolve("missing.pptx")));
 }
 @Test public void wordTargetedPatchPreservesFormattingImagesAndOtherParts()throws Exception{
  fixture("from docx import Document\nimport base64\nd=Document();p=d.add_paragraph();p.add_run('Body ').bold=True;p.add_run('old').italic=True\np=d.add_paragraph();p.add_run('Whole ').bold=True;p.add_run('target')\nd.add_paragraph('Same',style='Heading 1');d.add_paragraph('Same',style='Heading 1');d.add_paragraph('untouched')\nc=d.add_table(rows=1,cols=1).cell(0,0);c.paragraphs[0].add_run('Cell old').bold=True\nd.sections[0].header.paragraphs[0].text='HEAD old';d.sections[0].footer.paragraphs[0].text='FOOTER fixed'\nopen('pixel.png','wb').write(base64.b64decode('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII='));d.add_picture('pixel.png');d.save('word-source.docx')");
  DocumentTool t=new DocumentTool(ws,python,null);
  String ops="{\"operations\":[{\"type\":\"paragraph\",\"index\":2,\"text\":\"Rewritten\"},{\"type\":\"heading\",\"match\":\"Same\",\"occurrence\":2,\"text\":\"Second changed\"},{\"type\":\"cell\",\"table\":1,\"row\":1,\"column\":1,\"text\":\"New cell\"},{\"type\":\"replace\",\"find\":\"old\",\"replace\":\"new\",\"scope\":\"all\"}]}";
  ToolResult r=t.execute(a("docx_patch","path","word-source.docx","outputPath","word-patched.docx","data",ops));assertTrue(r.output,r.ok);
  fixture("from docx import Document\nimport zipfile\ns=Document('word-source.docx');d=Document('word-patched.docx');assert d.paragraphs[0].text=='Body new';assert d.paragraphs[0].runs[0].bold;assert d.paragraphs[0].runs[1].italic;assert d.paragraphs[1].text=='Rewritten';assert d.paragraphs[1].runs[0].bold;assert d.paragraphs[2].text=='Same';assert d.paragraphs[3].text=='Second changed';assert d.paragraphs[4].text=='untouched';assert d.tables[0].cell(0,0).text=='New cell';assert d.tables[0].cell(0,0).paragraphs[0].runs[0].bold;assert d.sections[0].header.paragraphs[0].text=='HEAD new';assert d.sections[0].footer.paragraphs[0].text=='FOOTER fixed';assert len(d.inline_shapes)==len(s.inline_shapes)==1;assert Document('word-source.docx').paragraphs[1].text=='Whole target'\nwith zipfile.ZipFile('word-source.docx') as a,zipfile.ZipFile('word-patched.docx') as b:\n assert [n for n in a.namelist() if n.startswith('word/media/')]==[n for n in b.namelist() if n.startswith('word/media/')]");
  r=t.execute(a("docx_patch","path","word-source.docx","outputPath","word-missing.docx","data","{\"operations\":[{\"type\":\"replace\",\"find\":\"absent\",\"replace\":\"x\"}]}"));assertFalse(r.ok);assertFalse(Files.exists(ws.cwd().resolve("word-missing.docx")));
  r=t.execute(a("docx_patch","path","word-source.docx","outputPath","word-ambiguous.docx","data","{\"operations\":[{\"type\":\"heading\",\"match\":\"Same\",\"text\":\"x\"}]}"));assertFalse(r.ok);assertTrue(r.output.contains("标题重复"));assertFalse(Files.exists(ws.cwd().resolve("word-ambiguous.docx")));
  assertFalse(t.execute(a("docx_patch","path","word-source.docx","outputPath","word-source.docx","data",ops)).ok);
  assertFalse(t.execute(a("docx_patch","path","word-source.docx","outputPath","wrong.txt","data",ops)).ok);
 }
 @Test public void wordReviewReportsStructureAndExplicitRuleIssues()throws Exception{
  fixture("from docx import Document\nfrom docx.shared import Pt\nd=Document();d.add_paragraph('Level one',style='Heading 1');d.add_paragraph('Level three',style='Heading 3');p=d.add_paragraph();r=p.add_run('{{NAME}} 2026-12-06');r.font.name='Arial';r.font.size=Pt(9);d.save('review.docx')");
  DocumentTool t=new DocumentTool(ws,python,null);
  ToolResult r=t.execute(a("docx_review","path","review.docx","data","{\"rules\":{\"requiredFonts\":[\"SimSun\"],\"bodyFontSizePt\":12,\"datePattern\":\"\\\\d{4}年\\\\d{1,2}月\\\\d{1,2}日\",\"requiredAttachments\":[\"附件一\"]}}"));assertTrue(r.output,r.ok);
  assertTrue(r.output.contains("heading_level_jump"));assertTrue(r.output.contains("unresolved_placeholder"));assertTrue(r.output.contains("\"code\": \"font\""));assertTrue(r.output.contains("font_size"));assertTrue(r.output.contains("date_format"));assertTrue(r.output.contains("missing_attachment_reference"));assertTrue(r.output.contains("\"visualVerified\": false"));assertTrue(r.output.contains("\"structuralOnly\": true"));
  assertFalse(Files.exists(ws.cwd().resolve("review.docx.material-state.json")));
 }
 @Test public void wordFormattingIsExplicitAndPreservesEmphasis()throws Exception{
  fixture("from docx import Document\nd=Document();p=d.add_paragraph();p.add_run('Bold').bold=True;p.add_run(' and italic').italic=True;d.add_paragraph('Heading',style='Heading 1');d.add_table(rows=1,cols=1).cell(0,0).text='Cell';d.sections[0].header.paragraphs[0].text='Header';d.save('format.docx')");
  DocumentTool t=new DocumentTool(ws,python,null);
  String config="{\"page\":{\"marginCm\":2.54},\"body\":{\"font\":\"Arial\",\"sizePt\":12,\"lineSpacing\":1.5},\"headings\":{\"1\":{\"font\":\"Arial\",\"sizePt\":16,\"bold\":true}},\"table\":{\"font\":\"Arial\",\"sizePt\":10}}";
  ToolResult r=t.execute(a("docx_format","path","format.docx","outputPath","formatted.docx","data",config));assertTrue(r.output,r.ok);
  fixture("from docx import Document\nfrom docx.shared import Cm\nd=Document('formatted.docx');p=d.paragraphs[0];assert p.runs[0].bold and p.runs[1].italic;assert p.runs[0].font.name=='Arial';assert abs(p.runs[0].font.size.pt-12)<.01;assert p.paragraph_format.line_spacing==1.5;assert d.paragraphs[1].runs[0].bold;assert abs(d.paragraphs[1].runs[0].font.size.pt-16)<.01;assert abs(d.tables[0].cell(0,0).paragraphs[0].runs[0].font.size.pt-10)<.01;assert abs(d.sections[0].top_margin.cm-2.54)<.01;assert d.sections[0].header.paragraphs[0].text=='Header';assert Document('format.docx').paragraphs[0].runs[0].font.name!='Arial'");
  assertTrue(DocumentTool.readOnlyAction("docx_review"));assertFalse(DocumentTool.readOnlyAction("docx_patch"));assertFalse(DocumentTool.readOnlyAction("docx_format"));
 }
 @Test public void wordMailMergeHasReceiptsResumeAndSafeNames()throws Exception{
  fixture("from docx import Document\nd=Document();p=d.add_paragraph();p.add_run('{{NA');p.add_run('ME}} / {{DEPT}}');d.sections[0].header.paragraphs[0].text='{{NAME}}';d.save('merge-template.docx')");
  DocumentTool t=new DocumentTool(ws,python,null);
  String rows="{\"nameField\":\"ID\",\"rows\":[{\"ID\":\"A-001\",\"NAME\":\"张三\",\"DEPT\":\"综合部\"},{\"ID\":\"A-002\",\"NAME\":\"李四\",\"DEPT\":\"财务部\"}]}";
  ToolResult r=t.execute(a("docx_mail_merge","path","merge-template.docx","outputPath","merged","data",rows));assertTrue(r.output,r.ok);assertTrue(r.output.contains("\"created\": 2"));
  fixture("from docx import Document\nimport json\na=Document('merged/A-001.docx');b=Document('merged/A-002.docx');assert a.paragraphs[0].text=='张三 / 综合部';assert a.sections[0].header.paragraphs[0].text=='张三';assert b.paragraphs[0].text=='李四 / 财务部';r=json.load(open('merged/mail-merge-receipt.json',encoding='utf-8'));assert r['created']==2 and r['failed']==0");
  String resume=rows.substring(0,rows.length()-1)+",\"resume\":true}";
  r=t.execute(a("docx_mail_merge","path","merge-template.docx","outputPath","merged","data",resume));assertTrue(r.output,r.ok);assertTrue(r.output.contains("\"skipped\": 2"));
  r=t.execute(a("docx_mail_merge","path","merge-template.docx","outputPath","merged-safe","data","{\"nameField\":\"ID\",\"rows\":[{\"ID\":\"../escape\",\"NAME\":\"x\"},{\"ID\":\"ok\",\"NAME\":\"y\"}]}"));assertTrue(r.output,r.ok);assertTrue(r.output.contains("\"failed\": 1"));assertTrue(Files.exists(ws.cwd().resolve("merged-safe/ok.docx")));assertFalse(Files.exists(ws.cwd().resolve("escape.docx")));
 }
 @Test public void wordComparisonReportCoversBodyTablesAndHeaders()throws Exception{
  fixture("from docx import Document\na=Document();a.add_paragraph('same');a.add_paragraph('old');a.add_table(rows=1,cols=1).cell(0,0).text='before';a.sections[0].header.paragraphs[0].text='head old';a.save('compare-a.docx');b=Document();b.add_paragraph('same');b.add_paragraph('new');b.add_table(rows=1,cols=1).cell(0,0).text='after';b.sections[0].header.paragraphs[0].text='head new';b.save('compare-b.docx')");
  DocumentTool t=new DocumentTool(ws,python,null);
  ToolResult r=t.execute(a("docx_compare","path","compare-a.docx","otherPath","compare-b.docx","outputPath","comparison.docx"));assertTrue(r.output,r.ok);assertTrue(r.output.contains("\"equal\": false"));
  fixture("from docx import Document\nd=Document('comparison.docx');text='\\n'.join(p.text for p in d.paragraphs);assert 'old' in text and 'new' in text and 'before' in text and 'after' in text and 'head old' in text and 'head new' in text;assert '不判断视觉排版' in text");
  assertFalse(t.execute(a("docx_compare","path","compare-a.docx","otherPath","compare-b.docx","outputPath","compare-b.docx")).ok);
 }
 @Test public void powerPointNativeChartsAndSpeakerNotesAreRealObjects()throws Exception{
  DocumentTool t=new DocumentTool(ws,python,null);
  String config="{\"title\":\"数据汇报\",\"sections\":[{\"heading\":\"趋势\",\"notes\":\"讲解口径：内网数据\",\"charts\":[{\"type\":\"column\",\"title\":\"月度数量\",\"categories\":[\"一月\",\"二月\"],\"series\":[{\"name\":\"数量\",\"values\":[3,5]}]}]}]}";
  ToolResult r=t.execute(a("pptx_report","outputPath","charts.pptx","data",config));assertTrue(r.output,r.ok);
  fixture("from pptx import Presentation\nimport zipfile\np=Presentation('charts.pptx');assert len(p.slides)==3;assert '内网数据' in p.slides[1].notes_slide.notes_text_frame.text;charts=[s for s in p.slides[2].shapes if getattr(s,'has_chart',False)];assert len(charts)==1;c=charts[0].chart;assert list(c.series[0].values)==[3.0,5.0]\nwith zipfile.ZipFile('charts.pptx') as z: assert any(n.startswith('ppt/embeddings/') and n.endswith('.xlsx') for n in z.namelist())");
  r=t.execute(a("pptx_report","outputPath","bad-chart.pptx","data","{\"title\":\"x\",\"sections\":[{\"charts\":[{\"categories\":[\"a\"],\"series\":[{\"values\":[\"not-number\"]}]}]}]}"));assertFalse(r.ok);assertFalse(Files.exists(ws.cwd().resolve("bad-chart.pptx")));
 }
 @Test public void powerPointStructuralReviewFlagsCandidatesWithoutClaimingRendering()throws Exception{
  fixture("from pptx import Presentation\nfrom pptx.util import Inches\np=Presentation();s=p.slides.add_slide(p.slide_layouts[6]);box=s.shapes.add_textbox(-Inches(1),0,Inches(2),Inches(1));box.text='Outside';p.slides.add_slide(p.slide_layouts[6]);p.save('review-deck.pptx')");
  DocumentTool t=new DocumentTool(ws,python,null);ToolResult r=t.execute(a("pptx_review","path","review-deck.pptx"));assertTrue(r.output,r.ok);
  assertTrue(r.output.contains("outside_slide"));assertTrue(r.output.contains("blank_slide"));assertTrue(r.output.contains("\"rendered\": false"));assertTrue(r.output.contains("\"visualVerified\": false"));assertTrue(DocumentTool.readOnlyAction("pptx_review"));
 }
 @Test public void permissionsRejectNewOutputsInReadOnlyMode()throws Exception{
  Config c=Config.load(ws.cwd());c.set("permission.mode","read-only");ConfirmGate gate=new ConfirmGate(c,new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
  assertFalse(gate.check(new ExcelTool(ws,python),a("patch_cells","outputPath","new.xlsx")));
  assertFalse(gate.check(new DocumentTool(ws,python,null),a("docx_report","outputPath","new.docx")));
  assertTrue(gate.check(new DocumentTool(ws,python,null),a("pdf_view")));
 }
}
