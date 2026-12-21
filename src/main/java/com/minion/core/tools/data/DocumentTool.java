package com.minion.core.tools.data;

import com.minion.core.tools.ToolArguments;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.checkpoint.CheckpointStore;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.TextFiles;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.python.PythonRuntime;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.multipdf.PDFMergerUtility;
import org.apache.pdfbox.multipdf.Splitter;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Word/PDF/PPT 离线文档工具；读取与 PDF 操作 Java 原生，Office 生成使用可选 Python 库。 */
public final class DocumentTool implements Tool {
    private static final int MAX_TEXT = 200_000;
    private static final String DATA_HELP="data 为 JSON 字符串。docx_template:{fields:{名:文字}}；docx_mail_merge:{rows:[...],nameField,conflict:error|skip|overwrite,resume:false,continueOnError:true}，outputPath 为目录；docx_compare 用 otherPath；docx_report:{title,fields,styles,evidence,sections}，事实须带证据ID；docx_patch:{operations:[paragraph/heading/cell/replace],allowNoop:false}；docx_review:{rules:{requiredFonts,bodyFontSizePt,datePattern,requiredAttachments}}；docx_format:{page,body,headings,table}，仅改显式配置；pptx_report:{title,subtitle,keepTemplateSlides,sections:[heading,bullets,tables,notes,charts,images]}；pptx_patch:{operations:[{slide,shapeId/shapeName,find,replace}]}；pdf_pages:{rotate,crop,deletePages,order}，order 含全部保留页；pdf_bookmarks:{items:[{title,page}],replaceExisting}；pdf_extract_images:{pages,overwrite}；pdf_redact:{dpi,regions:[{pages,x,y,width,height}]}；pdf_table:{regions:[{page,rowBoundaries,columnBoundaries}]}；office_batch_convert:{conflict,resume,continueOnError}，paths 为 DOCX/PPTX/XLSX。images 仅工作区 PNG/JPG。";
    static String help(String topic) {
        if(topic==null||topic.trim().isEmpty()||"all".equals(topic))return DATA_HELP+"\n输出默认不覆盖源文件；生成/转换后用 pdf_view 逐页复核。";
        if("pdf".equals(topic))return "pdf_pages:{rotate,crop,deletePages,order}；pdf_bookmarks:{items:[{title,page}]}；pdf_redact:{dpi,regions:[{pages,x,y,width,height}]}；pdf_table:{regions:[{page,rowBoundaries,columnBoundaries}]}；pdf_extract_images:{pages,overwrite}。坐标相对 cropBox，生成后用 pdf_view 复核。";
        if("word".equals(topic))return "docx_template:{fields}；docx_mail_merge:{rows,nameField,conflict,resume,continueOnError}；docx_report:{title,fields,styles,evidence,sections}；docx_patch:{operations:[paragraph/heading/cell/replace],allowNoop}；docx_review/docx_format 仅处理显式规则。";
        if("ppt".equals(topic))return "pptx_report:{title,subtitle,keepTemplateSlides,sections:[heading,bullets,tables,notes,charts,images]}；pptx_patch:{operations:[{slide,shapeId/shapeName,find,replace}]}；images 仅工作区 PNG/JPG。";
        if("office".equals(topic))return "office_preview/office_convert 用本机 Office/WPS/LibreOffice；office_batch_convert:{paths,conflict,resume,continueOnError}，outputPath 为目录；转换后用 pdf_view 复核。";
        if("ocr".equals(topic))return "pdf_ocr 用本地 Tesseract 添加文字层，可设 language/fontPath/autoOrient；ocr 识别图片，ocr_status 检查引擎；扫描页方向须人工复核。";
        return null;
    }
    private final Workspace workspace;
    private final PythonRuntime python;
    private final CheckpointStore checkpoints;
    private final com.minion.core.config.Config config;
    private final com.minion.core.tools.confirm.ConfirmGate confirm;

    public DocumentTool(Workspace workspace, PythonRuntime python, CheckpointStore checkpoints) {
        this(workspace,python,checkpoints,null,null);
    }
    public DocumentTool(Workspace workspace, PythonRuntime python, CheckpointStore checkpoints,
                        com.minion.core.config.Config config,com.minion.core.tools.confirm.ConfirmGate confirm) {
        this.workspace = workspace; this.python = python; this.checkpoints = checkpoints;
        this.config=config;this.confirm=confirm;
    }
    @Override public String name() { return "Document"; }
    @Override public String description() {
        return "离线 Word/PDF/OFD/GD/PPT：读取、OCR、创建、局部修改、合并拆分与转换。生成后用 pdf_view 复核；action=help&topic=pdf|word|ppt|office|ocr 查看 data 和路径参数。配图先用 Chart 生成 PNG。";
    }
    @Override public JsonObject schema() {
        JsonObject schema=SchemaGenerator.objectSchema("Word/PDF/OFD/GD/PPT 文档工具",
                new String[]{"action","path","otherPath","paths","outputPath","exportPath","data","find","replace","startPage","endPage","pageTextOffset","imageIndex","dpi","x","y","width","height","rotate","language","psm","fontPath","minConfidence","autoOrient"}, new String[]{"action"});
        schema.getAsJsonObject("properties").getAsJsonObject("data").addProperty("description",
                "JSON字符串；各动作的 fields/operations/regions 等完整格式见 action=help 分主题说明");
        JsonObject topic=new JsonObject();topic.addProperty("type","string");schema.getAsJsonObject("properties").add("topic",topic);
        schema.getAsJsonObject("properties").getAsJsonObject("startPage").addProperty("description","从1开始；单页视图每次1页，读取分页上限见 help");
        schema.getAsJsonObject("properties").getAsJsonObject("pageTextOffset").addProperty("description","ofd_read 续读偏移；同页须固定页码范围");
        schema.getAsJsonObject("properties").getAsJsonObject("imageIndex").addProperty("description","只用于ofd_view/ofd_ocr；一页多个内嵌图时选择第几张，从1开始");
        schema.getAsJsonObject("properties").getAsJsonObject("exportPath").addProperty("description","GD 阅读器导出副本路径（非 outputPath）");
        schema.getAsJsonObject("properties").getAsJsonObject("outputPath").addProperty("description","新输出文件或动作规定的目录；扩展名与默认不覆盖规则见 help");
        schema.getAsJsonObject("properties").getAsJsonObject("autoOrient").addProperty("description","pdf_ocr 空白页自动旋转；方向仍须人工验收");
        schema.getAsJsonObject("properties").getAsJsonObject("fontPath").addProperty("description","本地 TTF 字体");
        return schema;
    }
    static final List<String> WRITE_ACTIONS=Collections.unmodifiableList(Arrays.asList(
            "pdf_merge","pdf_split","pdf_pages","pdf_ocr","pdf_bookmarks","pdf_extract_images","pdf_redact","pdf_table",
            "docx_create","docx_replace","docx_template","docx_mail_merge","docx_compare","docx_report","docx_patch","docx_format",
            "pptx_create","pptx_report","pptx_patch","office_preview","office_convert","office_batch_convert"));
    public static boolean writeAction(String action){return action!=null&&WRITE_ACTIONS.contains(action.trim().toLowerCase(Locale.ROOT));}
    @Override public boolean isHighRisk(JsonObject args) {
        String a=text(args,"action").toLowerCase(Locale.ROOT);
        if (!writeAction(a)) return false;
        String out=text(args,"outputPath");
        return out.isEmpty()||Files.exists(resolve(out))
                ||(a.equals("docx_report")&&Files.exists(resolve(out+".material-state.json")));
    }
    public static boolean readOnlyAction(String action) {
        return Arrays.asList("help","inspect","extract","schema","pdf_read","pdf_view","ofd_read","ofd_view","ofd_ocr","gd_read","gd_view","ocr","ocr_status","docx_validate","docx_review","pptx_review").contains(action);
    }
    @Override public ToolResult execute(JsonObject args) throws Exception {
        if(args.has("action")&&!args.get("action").isJsonPrimitive())return ToolResult.errorWithoutSideEffects("action 必须是标量");
        if(args.has("topic")&&!args.get("topic").isJsonNull()&&!args.get("topic").isJsonPrimitive())return ToolResult.errorWithoutSideEffects("topic 必须是标量");
        String action=text(args,"action").toLowerCase(Locale.ROOT);
        if("help".equals(action)) {
            String help=help(text(args,"topic").trim().toLowerCase(Locale.ROOT));
            return help==null?ToolResult.errorWithoutSideEffects("topic 仅支持 pdf/word/ppt/office/ocr/all"):ToolResult.success(help);
        }
        if ("ocr_status".equals(action)) return ocrStatus();
        if ("gd_read".equals(action)||"gd_view".equals(action)) return readGd(requireInput(args),args,false,"gd_view".equals(action));
        if (Arrays.asList("ofd_read","ofd_view","ofd_ocr").contains(action)) {
            Path input=requireInput(args);
            if (!"ofd".equals(ext(input)) && !(GdSupport.isGd(input)&&GdSupport.detect(input)==GdSupport.Kind.OFD))
                return ToolResult.errorWithoutSideEffects("此动作仅支持实际内容为OFD的文件");
            try {
                if ("ofd_read".equals(action)) return OfdSupport.read(input,args);
                String lang=text(args,"language");if(lang.isEmpty())lang=config==null?"chi_sim+eng":config.ocrLanguage();
                return OfdSupport.scan(input,args,Paths.get(workspace.workDir()).toAbsolutePath().normalize(),
                        "ofd_ocr".equals(action),config==null?"tesseract":config.ocrPath(),lang);
            } catch (java.io.IOException invalid) {
                return ToolResult.errorWithoutSideEffects(OfdSupport.readableError(invalid).getMessage());
            }
        }
        if ("pdf_read".equals(action)||"pdf_view".equals(action)) {
            Path input=requireInput(args);
            if(!"pdf".equals(ext(input))&&!(GdSupport.isGd(input)&&GdSupport.detect(input)==GdSupport.Kind.PDF))
                return ToolResult.errorWithoutSideEffects("此动作仅支持实际内容为PDF的文件");
            return PdfViews.read(input,args,"pdf_view".equals(action),workspace.cwd().resolve(".minion/tmp"));
        }
        if ("ocr".equals(action)) {
            Path input=requireInput(args);
            ToolResult pixels=com.minion.core.tools.ViewImageTool.load(input,new JsonObject());
            if(!pixels.ok)return pixels;
            String lang=text(args,"language");if(lang.isEmpty())lang=config==null?"chi_sim+eng":config.ocrLanguage();
            ToolResult r=LocalOcr.read(config==null?"tesseract":config.ocrPath(),lang,input,integer(args,"psm",3));
            if(r.ok)r.images=pixels.images;return r;
        }
        if ("office_batch_convert".equals(action)) return batchConvertOffice(args);
        if (java.util.Arrays.asList("docx_template","docx_mail_merge","docx_compare","docx_report","docx_patch","docx_review","docx_format","pptx_report","pptx_review","pptx_patch","docx_validate","office_preview","office_convert").contains(action))
            return enhancedOffice(action,args);
        if ("schema".equals(action)) return schema(args);
        if ("extract".equals(action)||"inspect".equals(action)) {
            Path input=requireInput(args);
            String ext=ext(input);
            if ("gd".equals(ext)) return readGd(input,args,"inspect".equals(action),false);
            if ("pdf".equals(ext)) return extractPdf(input, "inspect".equals(action));
            if ("ofd".equals(ext)) try {
                return "inspect".equals(action)?OfdSupport.inspect(input):OfdSupport.read(input,args);
            } catch(java.io.IOException invalid) {
                return ToolResult.errorWithoutSideEffects(OfdSupport.readableError(invalid).getMessage());
            }
            if ("docx".equals(ext)||"pptx".equals(ext)||"xlsx".equals(ext)) return ToolResult.success(extractText(input));
            return ToolResult.error("仅支持 PDF/OFD/GD/DOCX/PPTX/XLSX");
        }
        if ("pdf_merge".equals(action)) return mergePdf(args);
        if ("pdf_split".equals(action)) return splitPdf(args);
        if ("pdf_pages".equals(action)) return editPdfPages(args);
        if ("pdf_ocr".equals(action)) return ocrPdf(args);
        if (Arrays.asList("pdf_bookmarks","pdf_extract_images","pdf_redact","pdf_table").contains(action)) return enhancePdf(action,args);
        if ("docx_create".equals(action)||"docx_replace".equals(action)||"pptx_create".equals(action)) return pythonOffice(action,args);
        return ToolResult.error("未知 action: "+action+"；请参照Document工具说明");
    }

    /** 路线图 T18：path 是文件 → 该文档的结构大纲；是目录 → 目录下文档的结构摘要。只读；结果按“路径+大小+修改时间”缓存。
     *  工作区之外、经用户批准才读的文件不写缓存（大纲不落到工作区里）。 */
    private ToolResult schema(JsonObject args) {
        String raw=text(args,"path");
        Path target=raw.isEmpty()?workspace.cwd():resolve(raw);
        ToolResult guard=PathsGuard.errorIfOutside(workspace,null,null,target);
        if(guard!=null&&(confirm==null||!confirm.checkReadOutside(this,args,target.toString())))
            return ToolResult.errorWithoutSideEffects(guard.output);
        if(!Files.exists(target))return ToolResult.errorWithoutSideEffects("路径不存在: "+target);
        if(Files.isRegularFile(target)&&DocSchemaIndex.legacy(target))
            return ToolResult.errorWithoutSideEffects("旧版 .doc/.xls/.ppt 是二进制格式，读不出结构；请先另存为 .docx/.xlsx/.pptx");
        try {
            Path cache=DocSchemaIndex.cacheDir(Paths.get(workspace.workDir()));
            return ToolResult.success(Files.isDirectory(target)?DocSchemaIndex.summarize(target,cache)
                    :PathsGuard.inside(workspace.workDir(),target)?DocSchemaIndex.cached(target,cache):DocSchemaIndex.describe(target));
        }catch(java.io.IOException invalid){return ToolResult.errorWithoutSideEffects("文档结构读取失败: "+invalid.getMessage());}
    }

    private ToolResult readGd(Path input,JsonObject args,boolean inspect,boolean view)throws Exception{
        if(!GdSupport.isGd(input))return ToolResult.errorWithoutSideEffects("gd_read/gd_view须使用GD原件作为path");
        try {
            Path exported=text(args,"exportPath").isEmpty()?null:requireInput(args,"exportPath");
            Path work=Paths.get(workspace.workDir()).toAbsolutePath().normalize();
            return GdSupport.read(input,exported,args,inspect,view,work.resolve(".minion/tmp"),config);
        }catch(java.io.IOException invalid){return ToolResult.errorWithoutSideEffects(invalid.getMessage());}
    }

    private ToolResult extractPdf(Path input, boolean inspect) throws Exception {
        PDDocument doc=PDDocument.load(input.toFile());
        try {
            if(inspect) return ToolResult.success("PDF: "+input+"\n页数: "+doc.getNumberOfPages()+"\n加密: "+doc.isEncrypted());
            PDFTextStripper stripper=new PDFTextStripper();
            String text=stripper.getText(doc);
            if(text.trim().isEmpty()) return ToolResult.error("PDF 未提取到文字，可能是扫描件；请先运行 OCR");
            return ToolResult.success(limit(text));
        } finally { doc.close(); }
    }

    /** 知识库与其他核心工具复用的本地文本提取，不生成提示词边界。 */
    public static String extractText(Path input) throws Exception {
        String extension=ext(input);
        if("gd".equals(extension))return GdSupport.importText(input);
        if("ofd".equals(extension))return OfdSupport.importText(input);
        if("pdf".equals(extension))return extractPdfText(input);
        if("docx".equals(extension))return extractOoxml(input,"word/document.xml","</w:p>");
        if("pptx".equals(extension))return extractPptx(input);
        if("xlsx".equals(extension))return extractXlsx(input);
        if(("txt,md,csv,tsv,json,xml,yaml,yml,log,java,py,js,ts,html,css,sql,sh,ps1,bat,properties,ini,conf").contains(extension))
            return limit(TextFiles.decode(Files.readAllBytes(input)).text);
        throw new IllegalArgumentException("不支持提取的格式: "+extension);
    }

    public static String extractText(Path input,Workspace workspace,com.minion.core.config.Config config)throws Exception{
        if(GdSupport.isGd(input))return GdSupport.importText(input,Paths.get(workspace.workDir()).toAbsolutePath().normalize().resolve(".minion/tmp"),config);
        return extractText(input);
    }

    static String extractPdfText(Path input)throws Exception{
        try(PDDocument doc=PDDocument.load(input.toFile(),MemoryUsageSetting.setupTempFileOnly())){
            return limit(new PDFTextStripper().getText(doc));
        }
    }

    private ToolResult mergePdf(JsonObject args) throws Exception {
        List<Path> inputs=paths(text(args,"paths"));
        if(inputs.size()<2)return ToolResult.error("pdf_merge 的 paths 至少需要两个 PDF（JSON数组或逗号分隔）");
        Path out=requireOutput(args,"pdf_merge"); if(out==null)return ToolResult.error("pdf_merge 需要工作区内 outputPath");
        checkpoint(out,"Document.pdf_merge");
        PDFMergerUtility merger=new PDFMergerUtility();
        for(Path p:inputs){if(!Files.isRegularFile(p)||!"pdf".equals(ext(p)))return ToolResult.error("PDF 不存在: "+p);merger.addSource(p.toFile());}
        merger.setDestinationFileName(out.toString()); merger.mergeDocuments(MemoryUsageSetting.setupMainMemoryOnly());
        return ToolResult.success("已合并 PDF: "+out);
    }

    private ToolResult splitPdf(JsonObject args) throws Exception {
        Path input=requireInput(args); Path out=requireOutput(args,"pdf_split");
        if(out==null)return ToolResult.error("pdf_split 需要 outputPath（作为输出目录）");
        Files.createDirectories(out);
        PDDocument doc=PDDocument.load(input.toFile());
        try {
            int start=Math.max(1,integer(args,"startPage",1)); int end=Math.min(doc.getNumberOfPages(),integer(args,"endPage",doc.getNumberOfPages()));
            if(start>end)return ToolResult.error("页码范围非法");
            int count=0;
            for(int page=start;page<=end;page++){
                PDDocument one=new PDDocument();
                try{one.importPage(doc.getPage(page-1));one.save(out.resolve(String.format(Locale.ROOT,"page-%04d.pdf",page)).toFile());count++;}
                finally{one.close();}
            }
            return ToolResult.success("已拆分 "+count+" 页到: "+out);
        } finally { doc.close(); }
    }

    private ToolResult editPdfPages(JsonObject args)throws Exception{
        Path input=requireInput(args);Path out=requireOutput(args,"pdf_pages");
        if(out==null)return ToolResult.error("pdf_pages需要outputPath");
        if(!"pdf".equals(ext(input))||!"pdf".equals(ext(out)))return ToolResult.error("pdf_pages输入输出须为PDF");
        if(input.equals(out))return ToolResult.error("请输出新文件，不覆盖源PDF");
        if(Files.size(input)>50L*1024*1024)return ToolResult.error("PDF超过50MB，请先拆分");
        checkpoint(out,"Document.pdf_pages");
        JsonObject data=new Gson().fromJson(text(args,"data"),JsonObject.class);
        if(data==null)data=new JsonObject();
        PdfPageEditor.Receipt receipt=PdfPageEditor.edit(input,out,data);
        return ToolResult.success("已生成页面编辑副本: "+out+"\n"+receipt.summary());
    }

    private ToolResult enhancePdf(String action,JsonObject args)throws Exception{
        Path input=requireInput(args);Path out=requireOutput(args,action);
        if(out==null)return ToolResult.error(action+"需要工作区内outputPath");
        if(!"pdf".equals(ext(input)))return ToolResult.error(action+"输入须为PDF");
        if(Files.size(input)>50L*1024*1024)return ToolResult.error("PDF超过50MB，请先拆分");
        boolean directory="pdf_extract_images".equals(action);
        String expected="pdf_table".equals(action)?"csv":"pdf";
        if(!directory&&(!expected.equals(ext(out))||input.equals(out)))
            return ToolResult.error("输出须为新的."+expected+"文件，不覆盖源文件");
        JsonObject data=new Gson().fromJson(text(args,"data"),JsonObject.class);
        if(data==null)data=new JsonObject();
        if("pdf_bookmarks".equals(action)){
            checkpoint(out,"Document."+action);
            int count=PdfEnhancements.bookmarks(input,out,data);
            return ToolResult.success("已写入 "+count+" 个PDF书签: "+out+"；源文件未修改。");
        }
        if("pdf_extract_images".equals(action)){
            List<String> images=PdfEnhancements.extractImages(input,out,data);
            return ToolResult.success("已提取 "+images.size()+" 张去重图片到: "+out
                    +(images.isEmpty()?"\n选定页面没有可直接提取的内嵌位图。":"\n"+String.join("\n",images)));
        }
        checkpoint(out,"Document."+action);
        if("pdf_table".equals(action))
            return ToolResult.success(PdfEnhancements.extractTables(input,out,data)+"\n输出: "+out);
        return ToolResult.success(PdfEnhancements.redact(input,out,data)+"\n输出: "+out);
    }

    private ToolResult ocrPdf(JsonObject args)throws Exception{
        Path input=requireInput(args);Path out=requireOutput(args,"pdf_ocr");
        if(out==null)return ToolResult.error("pdf_ocr需要outputPath");
        if(!"pdf".equals(ext(input))||!"pdf".equals(ext(out)))return ToolResult.error("pdf_ocr输入输出须为PDF");
        if(input.equals(out))return ToolResult.error("请输出新文件，不覆盖源PDF");
        if(Files.size(input)>50L*1024*1024)return ToolResult.error("PDF超过50MB，请先拆分");
        checkpoint(out,"Document.pdf_ocr");
        Path font=text(args,"fontPath").isEmpty()?null:requireInput(args,"fontPath");
        String language=text(args,"language");if(language.isEmpty())language=config==null?"chi_sim+eng":config.ocrLanguage();
        int start=integer(args,"startPage",1),end=integer(args,"endPage",start);
        PdfOcr.Receipt receipt=PdfOcr.searchable(input,out,workspace.cwd().resolve(".minion/tmp"),
                config==null?"tesseract":config.ocrPath(),language,integer(args,"psm",3),integer(args,"dpi",150),
                start,end,args.has("minConfidence")?args.get("minConfidence").getAsDouble():0,font,
                args.has("autoOrient")&&args.get("autoOrient").getAsBoolean());
        return ToolResult.success("已生成带OCR文字层的PDF副本: "+out+"\n"+receipt.summary());
    }

    private ToolResult pythonOffice(String action,JsonObject args)throws Exception{
        Path input=null;
        if("docx_replace".equals(action))input=requireInput(args);
        Path out=requireOutput(args,action);if(out==null)return ToolResult.error(action+" 需要工作区内 outputPath");
        checkpoint(out,"Document."+action);
        Path helper=writeHelper();
        try{
            List<String> argv=Arrays.asList(action,input==null?EMPTY:input.toString(),out.toString(),arg(text(args,"data")),arg(text(args,"find")),arg(text(args,"replace")));
            PythonRuntime.RunResult r=python.runFile(helper,argv,workspace.cwd(),180);
            String output=r.output==null?"":r.output.trim();
            return r.ok()?ToolResult.success(output):ToolResult.error("文档生成失败；请检查 python-docx/python-pptx 兼容依赖\n"+output);
        }finally{Files.deleteIfExists(helper);}
    }

    private ToolResult ocrStatus(){
        return LocalOcr.status(config==null?"tesseract":config.ocrPath());
    }

    private ToolResult enhancedOffice(String action,JsonObject args)throws Exception {
        boolean conversion="office_preview".equals(action)||"office_convert".equals(action);
        boolean presentation="pptx_report".equals(action)||"pptx_review".equals(action)||"pptx_patch".equals(action);
        boolean directoryOutput="docx_mail_merge".equals(action);
        boolean optionalInput=("docx_report".equals(action)||"pptx_report".equals(action))&&text(args,"path").isEmpty();
        Path input=optionalInput?null:requireInput(args);
        if(input!=null){
            String extension=ext(input);
            boolean supported=conversion?Arrays.asList("docx","pptx","xlsx").contains(extension)
                    :presentation?"pptx".equals(extension):"docx".equals(extension);
            if(!supported)return ToolResult.error(conversion?"此动作仅支持DOCX/PPTX/XLSX"
                    :presentation?"此动作仅支持PPTX":"此动作仅支持DOCX");
        }
        Path other="docx_compare".equals(action)?requireInput(args,"otherPath"):null;
        if(other!=null&&!"docx".equals(ext(other)))return ToolResult.error("docx_compare的otherPath仅支持DOCX");
        if(other!=null&&Files.size(other)>50L*1024*1024)return ToolResult.error("对比DOCX超过50MB");
        if("pptx_patch".equals(action)&&input==null)return ToolResult.error("pptx_patch需要path");
        boolean readOnly="docx_validate".equals(action)||"docx_review".equals(action)||"pptx_review".equals(action);
        Path out=readOnly?null:requireOutput(args,action);
        if(!readOnly&&out==null)return ToolResult.error("需要outputPath，默认不覆盖原文件");
        if(out!=null&&input!=null&&out.equals(input))return ToolResult.error("请输出新文件，不覆盖源模板/文档");
        if(out!=null&&other!=null&&out.equals(other))return ToolResult.error("对比报告不能覆盖任一输入文档");
        if(out!=null){
            String expected=conversion?"pdf":presentation?"pptx":"docx";
            if(!directoryOutput&&!expected.equals(ext(out)))return ToolResult.error("outputPath须为."+expected);
            if("docx_report".equals(action)) {
                ToolResult guard=PathsGuard.errorIfOutside(workspace.workDir(),resolve(out+".material-state.json"));
                if(guard!=null)return guard;
            }
            if(!directoryOutput)checkpoint(out,action);
            if("docx_report".equals(action))checkpoint(resolve(out+".material-state.json"),action+".state");
        }
        if(input!=null&&Files.size(input)>50L*1024*1024)return ToolResult.error("Office文件超过50MB，请拆分处理");
        if(conversion)return convertOffice(input,out);
        JsonObject payload=new JsonObject();payload.addProperty("action",action);
        payload.addProperty("path",input==null?"":input.toString());payload.addProperty("outputPath",out==null?"":out.toString());
        payload.addProperty("otherPath",other==null?"":other.toString());
        payload.addProperty("workspace",workspace.cwd().toString());
        payload.addProperty("office",config==null?"soffice":config.officePath());
        payload.addProperty("data",text(args,"data"));
        payload.addProperty("statePath","");
        if("docx_validate".equals(action)&&input!=null) {
            Path state=resolve(input+".material-state.json");
            if(Files.isRegularFile(state)&&PathsGuard.errorIfOutside(workspace,null,null,state)==null&&Files.size(state)<=2L*1024*1024)
                payload.addProperty("statePath",state.toString());
        }
        return ResourcePython.run(python,workspace.cwd(),"office_workflow.py",payload);
    }

    /** 批量转换与单文件使用同一真实本地引擎，逐文件回执记录成功、失败、跳过及引擎。 */
    private ToolResult batchConvertOffice(JsonObject args)throws Exception{
        List<Path> inputs=paths(text(args,"paths"));
        if(inputs.isEmpty()||inputs.size()>200)return ToolResult.error("office_batch_convert的paths须含1到200个DOCX/PPTX/XLSX");
        for(Path input:inputs){
            if(!Files.isRegularFile(input))return ToolResult.error("输入文件不存在: "+input);
            if(!Arrays.asList("docx","pptx","xlsx").contains(ext(input)))
                return ToolResult.error("批量转换仅支持DOCX/PPTX/XLSX: "+input);
            if(Files.size(input)>50L*1024*1024)return ToolResult.error("Office文件超过50MB: "+input);
        }
        Path out=requireOutput(args,"office_batch_convert");
        if(out==null)return ToolResult.error("office_batch_convert需要工作区内outputPath目录");
        JsonObject data=new JsonObject();
        if(!text(args,"data").trim().isEmpty())data=new Gson().fromJson(text(args,"data"),JsonObject.class);
        String conflict=data.has("conflict")?data.get("conflict").getAsString():"error";
        boolean resume=data.has("resume")&&data.get("resume").getAsBoolean();
        boolean continueOnError=!data.has("continueOnError")||data.get("continueOnError").getAsBoolean();
        OfficeBatchConversion.Summary summary=OfficeBatchConversion.run(inputs,out,conflict,resume,continueOnError,input->{
            validateOfficePackage(input);
            com.minion.gui.artifact.OfficePreviewConverter.Conversion converted=
                    com.minion.gui.artifact.OfficePreviewConverter.convert(input,config==null?null:config.officePath());
            return converted==null?null:new OfficeBatchConversion.Result(converted.pdf,converted.engine);
        });
        return ToolResult.success(summary.text());
    }

    /** One conversion path for Word, PowerPoint and Excel; the receipt names the real local engine. */
    private ToolResult convertOffice(Path input,Path out)throws Exception{
        validateOfficePackage(input);
        com.minion.gui.artifact.OfficePreviewConverter.Conversion converted=
                com.minion.gui.artifact.OfficePreviewConverter.convert(input,config==null?null:config.officePath());
        if(converted==null)return ToolResult.error("Office转换失败：未找到可用的Microsoft Office/WPS/LibreOffice，或转换超时；未生成PDF");
        Path stage=Files.createTempFile(out.getParent(),".office-convert-",".pdf");
        try{
            Files.copy(converted.pdf,stage,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            try{Files.move(stage,out,java.nio.file.StandardCopyOption.REPLACE_EXISTING,java.nio.file.StandardCopyOption.ATOMIC_MOVE);}
            catch(java.nio.file.AtomicMoveNotSupportedException e){Files.move(stage,out,java.nio.file.StandardCopyOption.REPLACE_EXISTING);}
        }finally{Files.deleteIfExists(stage);}
        return ToolResult.success("已转换PDF: "+out+"\n实际转换引擎: "+converted.engine
                +"\n转换成功不代表已视觉核验，请用Document pdf_view逐页检查。");
    }

    private static void validateOfficePackage(Path input)throws Exception{
        ZipFile zip=new ZipFile(input.toFile());
        try{
            long expanded=0;int entryCount=0;Enumeration<? extends ZipEntry> entries=zip.entries();
            while(entries.hasMoreElements()){
                if(++entryCount>10000)throw new IllegalArgumentException("Office包条目超过10000，未转换");
                ZipEntry entry=entries.nextElement();expanded+=Math.max(0,entry.getSize());
                if(expanded>100L*1024*1024)throw new IllegalArgumentException("Office解压体积超过100MB，未转换");
                String name=entry.getName().replace('\\','/').toLowerCase(Locale.ROOT);
                if(name.contains("vbaproject")||name.contains("/activex/")||name.contains("/embeddings/"))
                    throw new IllegalArgumentException("转换拒绝含宏、ActiveX或嵌入对象的文档，请先人工另存为安全副本");
                if(name.endsWith(".rels")){
                    String xml=readLimited(zip.getInputStream(entry),10*1024*1024);
                    if(java.util.regex.Pattern.compile("TargetMode\\s*=\\s*['\\\"]External['\\\"]",java.util.regex.Pattern.CASE_INSENSITIVE).matcher(xml).find())
                        throw new IllegalArgumentException("转换拒绝外部关系链接，防止Office更新链接访问外网；请先另存安全副本");
                }
            }
        }finally{zip.close();}
    }

    private Path requireInput(JsonObject args)throws Exception{
        return requireInput(args,"path");
    }
    private Path requireInput(JsonObject args,String key)throws Exception{
        String value=text(args,key);if(value.isEmpty())throw new IllegalArgumentException("缺少 "+key);
        Path p=resolve(value);ToolResult g=PathsGuard.errorIfOutside(workspace,null,null,p);
        if(g!=null&&(confirm==null||!confirm.checkReadOutside(this,args,p.toString())))throw new IllegalArgumentException(g.output);
        if(!Files.isRegularFile(p))throw new IllegalArgumentException("文件不存在: "+p);return p;
    }
    private Path requireOutput(JsonObject args,String action)throws Exception{
        String value=text(args,"outputPath");if(value.isEmpty())return null;Path p=resolve(value);
        ToolResult g=PathsGuard.errorIfOutside(workspace.workDir(),p);if(g!=null)throw new IllegalArgumentException("输出路径越出工作区");
        if(!"pdf_split".equals(action)&&p.getParent()!=null)Files.createDirectories(p.getParent());return p;
    }
    private List<Path> paths(String raw){
        List<Path> out=new ArrayList<Path>();if(raw==null||raw.trim().isEmpty())return out;
        try{JsonArray a=new Gson().fromJson(raw,JsonArray.class);for(JsonElement e:a)out.add(resolve(e.getAsString()));}
        catch(Exception e){for(String s:raw.split(","))if(!s.trim().isEmpty())out.add(resolve(s.trim()));}
        for(Path p:out){ToolResult g=PathsGuard.errorIfOutside(workspace,null,null,p);if(g!=null)throw new IllegalArgumentException(g.output);}
        return out;
    }
    private void checkpoint(Path out,String action)throws Exception{if(checkpoints!=null)checkpoints.create(out,action);}
    private Path writeHelper()throws Exception{Path d=workspace.cwd().resolve(".minion/tmp");Files.createDirectories(d);Path p=Files.createTempFile(d,"document-",".py");Files.write(p,PY_SCRIPT.getBytes(StandardCharsets.UTF_8));return p;}
    private Path resolve(String value){return PathsGuard.resolve(workspace.cwd().toString(),value).toAbsolutePath().normalize();}

    private static String extractOoxml(Path file,String entryName,String paragraphEnd)throws Exception{
        ZipFile zip=new ZipFile(file.toFile());try{ZipEntry e=zip.getEntry(entryName);if(e==null)return "未找到正文";return xmlText(read(zip.getInputStream(e)),paragraphEnd);}finally{zip.close();}
    }
    private static String extractPptx(Path file)throws Exception{
        ZipFile zip=new ZipFile(file.toFile());try{List<ZipEntry> slides=new ArrayList<ZipEntry>();Enumeration<? extends ZipEntry> en=zip.entries();while(en.hasMoreElements()){ZipEntry e=en.nextElement();if(e.getName().matches("ppt/slides/slide[0-9]+\\.xml"))slides.add(e);}Collections.sort(slides,new Comparator<ZipEntry>(){@Override public int compare(ZipEntry a,ZipEntry b){return a.getName().compareTo(b.getName());}});StringBuilder sb=new StringBuilder();for(ZipEntry e:slides)sb.append("\n["+e.getName()+"]\n").append(xmlText(read(zip.getInputStream(e)),"</a:p>"));return limit(sb.toString());}finally{zip.close();}
    }
    private static String extractXlsx(Path file)throws Exception{
        ZipFile zip=new ZipFile(file.toFile());
        try{
            List<ZipEntry> sheets=new ArrayList<ZipEntry>();Enumeration<? extends ZipEntry> en=zip.entries();
            while(en.hasMoreElements()){ZipEntry e=en.nextElement();if(e.getName().matches("xl/worksheets/sheet[0-9]+\\.xml"))sheets.add(e);}
            Collections.sort(sheets,new Comparator<ZipEntry>(){@Override public int compare(ZipEntry a,ZipEntry b){return a.getName().compareTo(b.getName());}});
            StringBuilder sb=new StringBuilder();for(ZipEntry e:sheets)sb.append("\n["+e.getName()+"]\n").append(xmlText(read(zip.getInputStream(e)),"</row>"));return limit(sb.toString());
        }finally{zip.close();}
    }
    private static String read(InputStream in)throws Exception{return readLimited(in,100*1024*1024);}
    private static String readLimited(InputStream in,int maxBytes)throws Exception{try{ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[8192];int n;int total=0;while((n=in.read(b))!=-1){total+=n;if(total>maxBytes)throw new IllegalArgumentException("Office内部条目解压超过上限");out.write(b,0,n);}return new String(out.toByteArray(),StandardCharsets.UTF_8);}finally{in.close();}}
    private static String xmlText(String xml,String paragraphEnd){String s=xml.replace(paragraphEnd,"\n").replace("</w:tr>","\n").replace("</a:tr>","\n");s=s.replaceAll("<[^>]+>","");s=s.replace("&lt;","<").replace("&gt;",">").replace("&amp;","&").replace("&quot;","\"").replace("&#39;","'");return limit(s.trim());}
    private static String limit(String s){return s.length()>MAX_TEXT?s.substring(0,MAX_TEXT)+"\n[内容已截断]":s;}
    private static String ext(Path p){String n=p.getFileName().toString();int i=n.lastIndexOf('.');return i<0?"":n.substring(i+1).toLowerCase(Locale.ROOT);}
    private static String text(JsonObject o,String k){return o.has(k)&&!o.get(k).isJsonNull()?o.get(k).getAsString():"";}
    private static int integer(JsonObject o,String k,int d){return ToolArguments.integer(o,k,d);}
    private static String arg(String v){return v==null||v.isEmpty()?EMPTY:v;}
    private static final String EMPTY="__MINION_EMPTY__";
    private static final String PY_SCRIPT=
            "from __future__ import print_function\nimport sys,json,os,shutil\naction,src,out,data,find,repl=sys.argv[1:7]\n"
          + "def val(v): return '' if v=='__MINION_EMPTY__' else v\nsrc,data,find,repl=map(val,[src,data,find,repl])\n"
          + "if action=='docx_create':\n from docx import Document\n d=Document()\n for p in json.loads(data or '[]'): d.add_paragraph(str(p))\n d.save(out)\n print('DOCX 已生成: '+out)\n"
          + "elif action=='docx_replace':\n from docx import Document\n d=Document(src); count=0\n for p in d.paragraphs:\n  if find in p.text: p.text=p.text.replace(find,repl); count+=1\n for t in d.tables:\n  for row in t.rows:\n   for c in row.cells:\n    if find in c.text: c.text=c.text.replace(find,repl); count+=1\n d.save(out)\n print('DOCX 已替换 %d 处: %s'%(count,out))\n"
          + "elif action=='pptx_create':\n from pptx import Presentation\n r=Presentation()\n slides=json.loads(data or '[]')\n for item in slides:\n  s=r.slides.add_slide(r.slide_layouts[1]); s.shapes.title.text=str(item.get('title','')); s.placeholders[1].text=str(item.get('content',''))\n r.save(out)\n print('PPTX 已生成: '+out)\n"
          + "else: raise ValueError('unsupported action')\n";
}
