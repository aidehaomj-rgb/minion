"""模板/报告/结构核验/可选LibreOffice预览。兼容Python3.7，不联网。"""
import json, os, sys, re, tempfile, hashlib, shutil, subprocess
with open(sys.argv[1], encoding='utf-8') as f:
    opt = json.load(f)
action, src, out = opt['action'], opt['path'], opt['outputPath']
def check_zip_expanded_size(path):
    if not path: return
    import zipfile
    with zipfile.ZipFile(path) as package:
        if sum(e.file_size for e in package.infolist()) > 100 * 1024 * 1024:
            raise ValueError('DOCX解压体积超过100MB，未读取')

if src:
    import zipfile
    check_zip_expanded_size(src)
    with zipfile.ZipFile(src) as package:
        if action == 'office_preview':
            names = [e.filename.lower() for e in package.infolist()]
            if any('vbaproject' in n or n.startswith(('word/activex/', 'word/embeddings/')) for n in names):
                raise ValueError('预览拒绝含宏、ActiveX或嵌入对象的文档，请先人工另存为安全副本')
            import xml.etree.ElementTree as ET
            for name in package.namelist():
                if name.endswith('.rels'):
                    root = ET.fromstring(package.read(name))
                    if any(e.attrib.get('TargetMode') == 'External' for e in root):
                        raise ValueError('预览拒绝外部关系链接，防止Office更新链接访问外网；请先另存安全副本')
data = json.loads(opt.get('data') or '{}')
if not isinstance(data, dict):
    raise ValueError('data须为JSON对象')

def paragraphs(container):
    for p in container.paragraphs:
        yield p
    for table in container.tables:
        for row in table.rows:
            for cell in row.cells:
                for p in paragraphs(cell):
                    yield p

def all_paragraphs(doc):
    for p in paragraphs(doc): yield p
    for section in doc.sections:
        for container in (section.header, section.footer, section.first_page_header, section.first_page_footer,
                          section.even_page_header, section.even_page_footer):
            for p in paragraphs(container): yield p

def replace_runs(p, token, replacement):
    # 逆序替换跨run占位符；保留未覆盖run的字体/样式，新增字继承起始run。
    matches = list(re.finditer(re.escape(token), p.text))
    for match in reversed(matches):
        pos = 0
        for run in p.runs:
            text = run.text
            end = pos + len(text)
            if end > match.start() and pos < match.end():
                left = text[:max(0, match.start()-pos)]
                right = text[max(0, match.end()-pos):] if match.end() < end else ''
                run.text = left + (replacement if pos <= match.start() < end else '') + right
            pos = end
    return len(matches)

def replace_paragraph_text(p, text):
    """整段替换但保留段落样式和首个run字符格式，不用p.text抹掉全部格式。"""
    if p.runs:
        p.runs[0].text = str(text)
        for run in list(p.runs[1:]):
            run._element.getparent().remove(run._element)
    else:
        p.add_run(str(text))

def unique_paragraphs(doc, scope='all'):
    source = paragraphs(doc) if scope == 'body' else all_paragraphs(doc)
    visited = set()
    for p in source:
        if p._p in visited: continue
        visited.add(p._p)
        yield p

def positive_index(value, label, maximum):
    if isinstance(value, bool) or not isinstance(value, int) or not 1 <= value <= maximum:
        raise ValueError('%s须为1到%d的整数' % (label, maximum))
    return value

def set_run_font(run, font=None, size=None, bold=None):
    if font is not None:
        run.font.name = str(font)
        from docx.oxml.ns import qn
        run._element.get_or_add_rPr().rFonts.set(qn('w:eastAsia'), str(font))
    if size is not None:
        from docx.shared import Pt
        run.font.size = Pt(float(size))
    if bold is not None: run.bold = bool(bold)

def configured_number(value, label, minimum=0, maximum=1000):
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not minimum <= float(value) <= maximum:
        raise ValueError('%s须为%g到%g之间的数值' % (label, minimum, maximum))
    return float(value)

def save_doc_atomic(doc, destination):
    fd, stage = tempfile.mkstemp(suffix='.docx', dir=os.path.dirname(os.path.abspath(destination)))
    os.close(fd)
    try:
        doc.save(stage)
        from docx import Document
        Document(stage)  # 验证包可重新打开；不等于排版视觉验收。
        os.replace(stage, destination)
    finally:
        if os.path.exists(stage): os.unlink(stage)

def save_atomic(doc):
    save_doc_atomic(doc, out)

def evidence_list():
    evidence = data.get('evidence', [])
    if not isinstance(evidence, list) or len(evidence) > 5000:
        raise ValueError('evidence须为不超过5000项的数组')
    ids = set()
    for item in evidence:
        if not isinstance(item, dict) or not item.get('id') or item['id'] in ids:
            raise ValueError('证据ID缺失/重复')
        ids.add(item['id'])
        # 来源仅作为定位文本；不读取其中的任意路径，不据路径字符串保证证据存在。
        if not item.get('source') or not item.get('location'):
            raise ValueError('证据须含source和location(页码/表行/段落)')
    return evidence, ids

def report_state(doc, evidence):
    # 跟随产出文件的一份材料状态，原任务权威仍是Agent任务状态，不替换用户指令。
    state = {'artifact': out, 'phase': 'drafted_not_visually_verified',
             'sections': [{'heading': s.get('heading', ''), 'status': s.get('status', '待核实'), 'evidenceIds': s.get('evidenceIds', [])} for s in data.get('sections', [])],
             'evidence': evidence, 'visualVerified': False,
             'note': '来源是用户/Agent登记的定位信息，不代表已核对；需要docx_validate和office_preview后逐页复核'}
    with open(out, 'rb') as f:
        state['artifactSha256'] = hashlib.sha256(f.read()).hexdigest()
    fd, stage = tempfile.mkstemp(suffix='.json', dir=os.path.dirname(os.path.abspath(out)))
    os.close(fd)
    try:
        with open(stage, 'w', encoding='utf-8') as f: json.dump(state, f, ensure_ascii=False, indent=2)
        os.replace(stage, out + '.material-state.json')
    finally:
        if os.path.exists(stage): os.unlink(stage)
    print('材料状态/证据清单: ' + out + '.material-state.json')

def report_images(items):
    # 路线图 T21：报告配图（如 Chart 工具生成的统计图）。只接受工作区内的 PNG/JPG，相对路径按输出文件所在目录解析；
    # 不下载、不读工作区外文件。返回的每一项 path 都是绝对路径。
    if items is None: items = []
    if not isinstance(items, list) or len(items) > 50:
        raise ValueError('images须为不超过50项的数组')
    workspace = os.path.abspath(opt.get('workspace') or os.path.dirname(os.path.abspath(out)))
    folder = os.path.dirname(os.path.abspath(out))
    resolved = []
    for item in items:
        if isinstance(item, str): item = {'path': item}
        if not isinstance(item, dict) or not item.get('path') or not isinstance(item['path'], str):
            raise ValueError('images每项须为{path,caption,widthCm}或图片路径字符串')
        path = os.path.abspath(os.path.join(folder, item['path']))
        try:
            inside = os.path.commonpath([path, workspace]) == workspace
        except ValueError: inside = False   # 不同盘符
        if not inside: raise ValueError('配图须在工作区内: ' + item['path'])
        if not os.path.isfile(path) or os.path.getsize(path) > 5 * 1024 * 1024:
            raise ValueError('配图不存在或超过5MB: ' + item['path'])
        if os.path.splitext(path)[1].lower() not in ('.png', '.jpg', '.jpeg'):
            raise ValueError('配图须为PNG/JPG: ' + item['path'])
        resolved.append({'path': path, 'caption': str(item.get('caption', ''))[:200], 'widthCm': item.get('widthCm', 15)})
    return resolved

if action == 'office_preview':
    # 独立临时用户配置避免连接已有Office进程；原DOCX不修改。
    with tempfile.TemporaryDirectory(prefix='minion-preview-', dir=os.path.dirname(os.path.abspath(out))) as temp:
        from pathlib import Path
        profile = Path(os.path.join(temp, 'profile')).as_uri()
        env = dict(os.environ)
        result = subprocess.run([opt.get('office') or 'soffice', '-env:UserInstallation=' + profile,
                                 '--headless', '--convert-to', 'pdf:writer_pdf_Export', '--outdir', temp, src],
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=90, env=env)
        made = os.path.join(temp, os.path.splitext(os.path.basename(src))[0] + '.pdf')
        if result.returncode != 0 or not os.path.isfile(made):
            raise RuntimeError('Office预览失败/缺少LibreOffice，未完成视觉核验: ' + result.stderr.decode('utf-8', 'replace')[:4000])
        with open(made, 'rb') as f:
            if f.read(5) != b'%PDF-': raise ValueError('预览输出不是PDF')
        os.replace(made, out)
    print('已生成预览PDF: %s；请用Document pdf_view逐页检查。转换成功不代表已视觉核验。' % out)
elif action == 'docx_template':
    from docx import Document
    doc = Document(src)
    fields = data.get('fields', {})
    if not isinstance(fields, dict) or not fields:
        raise ValueError('data.fields须为{占位符名称:替换文字}，模板用{{名称}}')
    count = 0
    visited = set()
    for p in all_paragraphs(doc):
        # 合并单元格、链接页眉可能重复出现，去重。
        if p._p in visited: continue
        visited.add(p._p)
        for key, value in fields.items():
            if not isinstance(value, (str, int, float, bool)) and value is not None:
                raise ValueError('fields值须为文字或标量')
            count += replace_runs(p, '{{' + str(key) + '}}', '' if value is None else str(value))
    pending = [p.text for p in all_paragraphs(doc) if re.search(r'\{\{[^}]+\}\}', p.text)]
    save_atomic(doc)
    print('模板已输出: %s；替换%d处；未替换段落%d（文本框/域/批注等特殊对象不保证处理）' % (out, count, len(pending)))
    print(json.dumps({'unresolvedSample': pending[:20], 'visualVerified': False}, ensure_ascii=False))
elif action == 'docx_report':
    from docx import Document
    doc = Document(src) if src else Document()
    for p in all_paragraphs(doc):
        for key, value in data.get('fields', {}).items(): replace_runs(p, '{{' + str(key) + '}}', str(value))
    styles = data.get('styles', {})
    for name in styles.values():
        if name not in doc.styles: raise ValueError('不存在的样式: ' + str(name))
    if data.get('title'): doc.add_heading(str(data['title']), 0)
    sections = data.get('sections', [])
    if not isinstance(sections, list) or not sections or len(sections) > 300:
        raise ValueError('sections须为1到300项的数组')
    evidence, ids = evidence_list()
    for section in sections:
        status = section.get('status', '待核实')
        if status not in ('原文', '分析', '已核对', '待核实'): raise ValueError('章节status须为原文/分析/已核对/待核实')
        references = section.get('evidenceIds', [])
        if not isinstance(references, list) or any(v not in ids for v in references): raise ValueError('章节引用不存在的证据ID')
        if status in ('原文', '已核对') and not references: raise ValueError('原文/已核对章节必须登记证据ID，不能无来源宣称已核对')
        level = int(section.get('level', 1))
        if level not in (1, 2, 3): raise ValueError('标题level须为1/2/3')
        heading = str(section.get('heading', ''))
        if heading:
            if styles.get('heading'): doc.add_paragraph(heading, style=styles['heading'])
            else: doc.add_heading(heading, level)
        doc.add_paragraph('[' + status + ']' + (' 来源证据: ' + ', '.join(references) if references else ''))
        content = section.get('paragraphs', [])
        if isinstance(content, str): content = content.splitlines()
        if not isinstance(content, list): raise ValueError('paragraphs须为数组或文字')
        for text in content: doc.add_paragraph(str(text), style=styles.get('body'))
        for table in section.get('tables', []):
            if not table: continue
            width = len(table[0])
            if width < 1 or width > 30 or len(table) > 500 or any(len(row) != width for row in table):
                raise ValueError('表格必须为等宽二维数组，最多500行30列')
            t = doc.add_table(rows=0, cols=width)
            if styles.get('table'): t.style = styles['table']
            for row in table:
                cells = t.add_row().cells
                for i, value in enumerate(row): cells[i].text = str(value)
        from docx.shared import Cm
        from docx.enum.text import WD_ALIGN_PARAGRAPH
        for item in report_images(section.get('images')):
            width_cm = float(item['widthCm'])
            if not 2 <= width_cm <= 22: raise ValueError('配图widthCm须在2到22之间')
            doc.add_picture(item['path'], width=Cm(width_cm))
            if item['caption']:
                caption = doc.add_paragraph(item['caption'])
                caption.alignment = WD_ALIGN_PARAGRAPH.CENTER
    if evidence:
        doc.add_heading('来源证据清单（定位信息，不代替原文复核）', 1)
        for item in evidence:
            doc.add_paragraph('%s | %s | %s' % (item['id'], item['source'], item['location']))
    save_atomic(doc)
    report_state(doc, evidence)
    print('材料已生成: ' + out + '；请docx_validate检查，再office_preview逐页复核。')
elif action == 'pptx_report':
    # 模板/母版来自用户PPTX；只追加新页，源文件永不覆盖。
    from pptx import Presentation
    from pptx.util import Inches
    prs = Presentation(src) if src else Presentation()
    if src and not data.get('keepTemplateSlides', False):
        for slide_id in list(prs.slides._sldIdLst):
            prs.part.drop_rel(slide_id.rId)
            prs.slides._sldIdLst.remove(slide_id)
    def layout(preferred):
        return prs.slide_layouts[min(preferred, len(prs.slide_layouts) - 1)]
    def title_shape(slide):
        if slide.shapes.title is not None: return slide.shapes.title
        return slide.shapes.add_textbox(int(prs.slide_width * .06), int(prs.slide_height * .05),
                                       int(prs.slide_width * .88), int(prs.slide_height * .12))
    def body_frame(slide):
        for placeholder in slide.placeholders:
            if placeholder != slide.shapes.title and placeholder.has_text_frame:
                return placeholder.text_frame
        return slide.shapes.add_textbox(int(prs.slide_width * .06), int(prs.slide_height * .2),
                                       int(prs.slide_width * .88), int(prs.slide_height * .3)).text_frame
    title, subtitle = str(data.get('title', '')), str(data.get('subtitle', ''))
    sections = data.get('sections', [])
    if not isinstance(sections, list) or not sections or len(sections) > 200:
        raise ValueError('sections须为1到200项的数组')
    first = prs.slides.add_slide(layout(0))
    title_shape(first).text = title
    if subtitle: body_frame(first).text = subtitle
    width, height, pictures = prs.slide_width, prs.slide_height, 0
    def add_table(slide, rows):
        if not rows: return
        columns = len(rows[0])
        if columns < 1 or columns > 10 or len(rows) > 30 or any(len(row) != columns for row in rows):
            raise ValueError('幻灯片表格须为等宽二维数组，最多30行10列')
        table = slide.shapes.add_table(len(rows), columns, int(width * 0.06), int(height * 0.55), int(width * 0.88), int(height * 0.36)).table
        for r, row in enumerate(rows):
            for c, value in enumerate(row): table.cell(r, c).text = str(value)[:200]
    charts_count = 0
    def set_notes(slide, notes):
        if notes is None: return
        if not isinstance(notes, (str, int, float)) or len(str(notes)) > 10000:
            raise ValueError('notes须为不超过10000字的文字')
        slide.notes_slide.notes_text_frame.text = str(notes)
    def add_native_chart(spec, heading):
        if not isinstance(spec, dict): raise ValueError('charts每项须为对象')
        categories = spec.get('categories')
        series = spec.get('series')
        if not isinstance(categories, list) or not 1 <= len(categories) <= 100:
            raise ValueError('chart.categories须为1到100项')
        if not isinstance(series, list) or not 1 <= len(series) <= 10:
            raise ValueError('chart.series须为1到10项')
        from pptx.chart.data import CategoryChartData
        from pptx.enum.chart import XL_CHART_TYPE
        types = {'column': XL_CHART_TYPE.COLUMN_CLUSTERED, 'bar': XL_CHART_TYPE.BAR_CLUSTERED,
                 'line': XL_CHART_TYPE.LINE_MARKERS, 'pie': XL_CHART_TYPE.PIE}
        kind = spec.get('type', 'column')
        if kind not in types: raise ValueError('chart.type仅支持column/bar/line/pie')
        if kind == 'pie' and len(series) != 1: raise ValueError('饼图只支持一个series')
        chart_data = CategoryChartData()
        chart_data.categories = [str(v) for v in categories]
        for item in series:
            if not isinstance(item, dict) or not isinstance(item.get('values'), list) \
                    or len(item['values']) != len(categories):
                raise ValueError('每个series.values须与categories等长')
            values = item['values']
            if any(isinstance(v, bool) or not isinstance(v, (int, float)) for v in values):
                raise ValueError('图表数据须为数值，不得把布尔值当数值')
            chart_data.add_series(str(item.get('name', '系列')), values)
        page = prs.slides.add_slide(layout(5))
        title_shape(page).text = str(spec.get('title') or heading or '数据图表')[:200]
        chart = page.shapes.add_chart(types[kind], int(width * .06), int(height * .2),
                                      int(width * .88), int(height * .68), chart_data).chart
        chart.has_legend = kind != 'pie' or len(categories) > 1
        set_notes(page, spec.get('notes'))
        return page
    for section in sections:
        if not isinstance(section, dict): raise ValueError('小节须为对象')
        images = report_images(section.get('images'))
        slide = prs.slides.add_slide(layout(1))
        title_shape(slide).text = str(section.get('heading', ''))[:200]
        set_notes(slide, section.get('notes'))
        bullets = section.get('bullets', [])
        if isinstance(bullets, str): bullets = bullets.splitlines()
        if not isinstance(bullets, list) or len(bullets) > 12:
            raise ValueError('bullets须为不超过12条的文字数组')
        frame = body_frame(slide)
        frame.clear()
        for i, line in enumerate(bullets):
            (frame.paragraphs[0] if i == 0 else frame.add_paragraph()).text = str(line)[:300]
        for table in section.get('tables', [])[:2]:
            if table: add_table(slide, table)
        for chart_spec in section.get('charts', []):
            add_native_chart(chart_spec, section.get('heading', ''))
            charts_count += 1
        for item in images:
            page = prs.slides.add_slide(layout(5))
            title_shape(page).text = (item['caption'] or str(section.get('heading', '')) or '配图')[:200]
            max_w, max_h = int(width * 0.9), int(height * 0.76)
            picture = page.shapes.add_picture(item['path'], 0, 0, width=max_w)
            if picture.height > max_h:
                ratio = max_h / float(picture.height)
                picture.width, picture.height = int(picture.width * ratio), max_h
            picture.left = (width - picture.width) // 2
            picture.top = int(height * 0.12) + (max_h - picture.height) // 2
            pictures += 1
    fd, stage = tempfile.mkstemp(suffix='.pptx', dir=os.path.dirname(os.path.abspath(out)))
    os.close(fd)
    try:
        prs.save(stage)
        Presentation(stage)  # 验证包可重新打开；不等于排版视觉验收。
        os.replace(stage, out)
    finally:
        if os.path.exists(stage): os.unlink(stage)
    print('演示文稿已生成: %s；共 %d 页，其中原生图表 %d 页、配图 %d 页；模板: %s。请用office_preview逐页复核。' %
          (out, len(prs.slides._sldIdLst), charts_count, pictures, src or '默认'))
elif action == 'pptx_review':
    from pptx import Presentation
    prs = Presentation(src)
    if len(prs.slides) > 2000: raise ValueError('PPT页数超过2000，未审查')
    reports, all_fonts = [], set()
    for number, slide in enumerate(prs.slides, 1):
        issues, text_shapes = [], []
        meaningful = False
        for shape in slide.shapes:
            label = {'shapeId': shape.shape_id, 'shapeName': shape.name}
            has_geom = None not in (shape.left, shape.top, shape.width, shape.height)
            if has_geom and (shape.left < 0 or shape.top < 0 or shape.left + shape.width > prs.slide_width
                    or shape.top + shape.height > prs.slide_height):
                issues.append(dict(label, code='outside_slide'))
            has_text = getattr(shape, 'has_text_frame', False)
            has_table = getattr(shape, 'has_table', False)
            has_chart = getattr(shape, 'has_chart', False)
            if has_table or has_chart or getattr(shape, 'shape_type', None) == 13: meaningful = True
            if has_text and shape.text_frame.text.strip():
                meaningful = True
                if has_geom: text_shapes.append(shape)
                for paragraph in shape.text_frame.paragraphs:
                    for run in paragraph.runs:
                        if run.font.name: all_fonts.add(run.font.name)
                if has_geom:
                    # 只作启发式预警，不把字符估算当作渲染后的溢出结论。
                    sizes = [run.font.size.pt for p in shape.text_frame.paragraphs for run in p.runs if run.font.size]
                    font_size = max(sizes) if sizes else 18
                    capacity = max(1, int(shape.width / 914400 * 72 / max(1, font_size) * 2))
                    estimated_lines = sum(max(1, (len(p.text) + capacity - 1) // capacity)
                                          for p in shape.text_frame.paragraphs)
                    available_lines = max(1, int(shape.height / 914400 * 72 / max(1, font_size * 1.2)))
                    if estimated_lines > available_lines * 1.25:
                        issues.append(dict(label, code='possible_text_overflow',
                                           estimatedLines=estimated_lines, availableLines=available_lines))
        for i, left in enumerate(text_shapes):
            for right in text_shapes[i + 1:]:
                width = max(0, min(left.left + left.width, right.left + right.width) - max(left.left, right.left))
                height = max(0, min(left.top + left.height, right.top + right.height) - max(left.top, right.top))
                smaller = min(left.width * left.height, right.width * right.height)
                if smaller and width * height / float(smaller) > .2:
                    issues.append({'code': 'possible_text_overlap', 'shapeIds': [left.shape_id, right.shape_id],
                                   'shapeNames': [left.name, right.name]})
        if not meaningful: issues.append({'code': 'blank_slide'})
        reports.append({'slide': number, 'shapeCount': len(slide.shapes),
                        'notesCharacters': len(slide.notes_slide.notes_text_frame.text) if slide.has_notes_slide else 0,
                        'issues': issues})
    print(json.dumps({'file': src, 'slides': reports, 'issueCount': sum(len(s['issues']) for s in reports),
                      'explicitFonts': sorted(all_fonts), 'structuralOnly': True,
                      'rendered': False, 'fontSubstitutionVerified': False,
                      'visualVerified': False}, ensure_ascii=False))
    print('这是几何和文字容量启发式审查，不是逐页渲染；重叠/溢出为候选问题。必须office_preview后pdf_view确认遮挡、空白和字体替换。')
elif action == 'pptx_patch':
    # 在源Presentation上定点修改，未选中的页和形状不重建。shapeId/shapeName用于避免误改同页对象。
    from pptx import Presentation
    prs = Presentation(src)
    operations = data.get('operations', [])
    if not isinstance(operations, list) or not operations or len(operations) > 100:
        raise ValueError('operations须为1到100项的数组')
    def shapes_in(shape):
        yield shape
        if getattr(shape, 'shape_type', None) == 6:
            for child in shape.shapes:
                for nested in shapes_in(child): yield nested
    def frames(shape):
        if getattr(shape, 'has_text_frame', False): yield shape.text_frame
        if getattr(shape, 'has_table', False):
            for row in shape.table.rows:
                for cell in row.cells: yield cell.text_frame
    def all_shapes(slide):
        for shape in slide.shapes:
            for nested in shapes_in(shape): yield nested
    changed_pages, replacements = set(), 0
    for operation in operations:
        if not isinstance(operation, dict): raise ValueError('每项operation须为对象')
        number = operation.get('slide')
        if isinstance(number, bool) or not isinstance(number, int) or not 1 <= number <= len(prs.slides):
            raise ValueError('slide须为有效的1起页码')
        slide = prs.slides[number - 1]
        candidates = list(all_shapes(slide))
        shape_id, shape_name = operation.get('shapeId'), operation.get('shapeName')
        if shape_id is not None and shape_name is not None:
            raise ValueError('shapeId和shapeName只能指定一个')
        if shape_id is not None:
            candidates = [s for s in candidates if s.shape_id == shape_id]
        elif shape_name is not None:
            candidates = [s for s in candidates if s.name == str(shape_name)]
        if not candidates: raise ValueError('第%d页找不到目标形状' % number)
        if (shape_id is not None or shape_name is not None) and len(candidates) != 1:
            raise ValueError('目标形状不唯一，请改用shapeId')
        if 'text' in operation:
            if shape_id is None and shape_name is None: raise ValueError('整形状替换text必须指定shapeId或shapeName')
            target_frames = list(frames(candidates[0]))
            if not target_frames: raise ValueError('目标形状没有可编辑文字')
            target_frames[0].text = str(operation['text'])
            replacements += 1
        else:
            find = operation.get('find')
            if not isinstance(find, str) or not find: raise ValueError('find须为非空文字；或提供text整形状替换')
            replacement = str(operation.get('replace', ''))
            before = replacements
            for shape in candidates:
                for frame in frames(shape):
                    for paragraph in frame.paragraphs:
                        replacements += replace_runs(paragraph, find, replacement)
            if replacements == before and not operation.get('allowNoop', False):
                raise ValueError('第%d页目标范围未找到find文字，未生成输出' % number)
        changed_pages.add(number)
    fd, stage = tempfile.mkstemp(suffix='.pptx', dir=os.path.dirname(os.path.abspath(out)))
    os.close(fd)
    try:
        prs.save(stage)
        checked = Presentation(stage)
        if len(checked.slides) != len(prs.slides): raise ValueError('保存前后页数不一致')
        os.replace(stage, out)
    finally:
        if os.path.exists(stage): os.unlink(stage)
    print(json.dumps({'file': out, 'slidesChanged': sorted(changed_pages),
                      'replacements': replacements, 'totalSlides': len(prs.slides),
                      'visualVerified': False}, ensure_ascii=False))
    print('局部修改完成；未选中的页面保持原内容，请用office_preview逐页复核。')
elif action == 'docx_mail_merge':
    from docx import Document
    rows = data.get('rows')
    if not isinstance(rows, list) or not 1 <= len(rows) <= 500:
        raise ValueError('rows须为1到500项的对象数组')
    name_field = data.get('nameField')
    conflict = data.get('conflict', 'error')
    if conflict not in ('error', 'skip', 'overwrite'): raise ValueError('conflict仅支持error/skip/overwrite')
    resume = bool(data.get('resume', False))
    continue_on_error = bool(data.get('continueOnError', True))
    os.makedirs(out, exist_ok=True)
    receipts = []
    for index, row in enumerate(rows, 1):
        target = None
        try:
            if not isinstance(row, dict): raise ValueError('每行须为字段对象')
            base = str(row.get(name_field, '')) if name_field else '%04d' % index
            base = base.strip()
            if not base or base in ('.', '..') or len(base) > 100 \
                    or re.search(r'[<>:"/\\|?*\x00-\x1f]', base) or base.endswith(('.', ' ')) \
                    or base.split('.')[0].upper() in ('CON','PRN','AUX','NUL','COM1','COM2','COM3','COM4','COM5','COM6','COM7','COM8','COM9','LPT1','LPT2','LPT3','LPT4','LPT5','LPT6','LPT7','LPT8','LPT9'):
                raise ValueError('nameField生成的文件名不安全: ' + base)
            target = os.path.join(out, base + '.docx')
            if os.path.exists(target):
                if resume or conflict == 'skip':
                    receipts.append({'row': index, 'file': target, 'status': 'skipped_existing'})
                    continue
                if conflict == 'error': raise ValueError('输出已存在，默认不覆盖: ' + target)
            doc = Document(src)
            replacements = 0
            for p in unique_paragraphs(doc, 'all'):
                for key, value in row.items():
                    if not isinstance(value, (str, int, float, bool)) and value is not None:
                        raise ValueError('字段值须为文字或标量')
                    replacements += replace_runs(p, '{{' + str(key) + '}}', '' if value is None else str(value))
            pending = [p.text for p in unique_paragraphs(doc, 'all') if re.search(r'\{\{[^}]+\}\}', p.text)]
            save_doc_atomic(doc, target)
            receipts.append({'row': index, 'file': target, 'status': 'created',
                             'replacements': replacements, 'unresolvedParagraphs': len(pending)})
        except Exception as error:
            receipts.append({'row': index, 'file': target, 'status': 'failed', 'error': str(error)[:1000]})
            if not continue_on_error: break
    receipt_path = os.path.join(out, 'mail-merge-receipt.json')
    fd, stage = tempfile.mkstemp(suffix='.json', dir=out)
    os.close(fd)
    try:
        with open(stage, 'w', encoding='utf-8') as f:
            json.dump({'template': src, 'rows': len(rows), 'receipts': receipts,
                       'created': sum(r['status'] == 'created' for r in receipts),
                       'failed': sum(r['status'] == 'failed' for r in receipts),
                       'skipped': sum(r['status'] == 'skipped_existing' for r in receipts)}, f, ensure_ascii=False, indent=2)
        os.replace(stage, receipt_path)
    finally:
        if os.path.exists(stage): os.unlink(stage)
    print(json.dumps({'outputDirectory': out, 'receipt': receipt_path,
                      'created': sum(r['status'] == 'created' for r in receipts),
                      'failed': sum(r['status'] == 'failed' for r in receipts),
                      'skipped': sum(r['status'] == 'skipped_existing' for r in receipts),
                      'visualVerified': False}, ensure_ascii=False))
elif action == 'docx_compare':
    from docx import Document
    import difflib
    other = opt.get('otherPath')
    if not other: raise ValueError('docx_compare需要otherPath')
    check_zip_expanded_size(other)
    left, right = Document(src), Document(other)
    def blocks(doc):
        values = ['正文/%d: %s' % (i, p.text) for i, p in enumerate(doc.paragraphs, 1)]
        for ti, table in enumerate(doc.tables, 1):
            for ri, row in enumerate(table.rows, 1):
                values.append('表%d/行%d: %s' % (ti, ri, ' | '.join(c.text for c in row.cells)))
        for si, section in enumerate(doc.sections, 1):
            values.extend('节%d页眉: %s' % (si, p.text) for p in section.header.paragraphs)
            values.extend('节%d页脚: %s' % (si, p.text) for p in section.footer.paragraphs)
        return values
    before, after = blocks(left), blocks(right)
    matcher = difflib.SequenceMatcher(None, before, after, autojunk=False)
    changes = [item for item in matcher.get_opcodes() if item[0] != 'equal']
    report = Document()
    report.add_heading('DOCX 文本与结构对比报告', 0)
    report.add_paragraph('原文件: ' + src)
    report.add_paragraph('对比文件: ' + other)
    for label, path in (('原文件SHA-256', src), ('对比文件SHA-256', other)):
        with open(path, 'rb') as f: digest = hashlib.sha256(f.read()).hexdigest()
        report.add_paragraph(label + ': ' + digest)
    report.add_paragraph('差异块: %d；对比范围: 正文、表格、常规页眉页脚；不判断视觉排版或对象级格式。' % len(changes))
    line_count = 0
    for tag, i1, i2, j1, j2 in changes:
        report.add_heading('%s：原%d-%d / 新%d-%d' % (tag, i1 + 1, i2, j1 + 1, j2), 1)
        for value in before[i1:i2]:
            if line_count >= 2000: break
            report.add_paragraph('- ' + value)
            line_count += 1
        for value in after[j1:j2]:
            if line_count >= 2000: break
            report.add_paragraph('+ ' + value)
            line_count += 1
        if line_count >= 2000:
            report.add_paragraph('差异报告达到2000行上限，其余差异未展开。')
            break
    if not changes: report.add_paragraph('对比范围内未发现文本或表格行差异。')
    save_atomic(report)
    print(json.dumps({'file': out, 'differenceBlocks': len(changes), 'equal': not changes,
                      'textAndStructureOnly': True, 'visualVerified': False}, ensure_ascii=False))
elif action == 'docx_patch':
    from docx import Document
    doc = Document(src)
    operations = data.get('operations', [])
    if not isinstance(operations, list) or not operations or len(operations) > 200:
        raise ValueError('operations须为1到200项的数组')
    changes, details = 0, []
    for operation in operations:
        if not isinstance(operation, dict): raise ValueError('每项operation须为对象')
        kind = operation.get('type')
        allow_noop = bool(operation.get('allowNoop', data.get('allowNoop', False)))
        if kind == 'paragraph':
            index = positive_index(operation.get('index'), 'index', len(doc.paragraphs))
            if 'text' not in operation: raise ValueError('paragraph操作须含text')
            replace_paragraph_text(doc.paragraphs[index - 1], operation['text'])
            changes += 1
            details.append({'type': kind, 'index': index, 'changes': 1})
        elif kind == 'heading':
            match = operation.get('match')
            if not isinstance(match, str) or not match or 'text' not in operation:
                raise ValueError('heading操作须含非空match和text')
            candidates = [p for p in doc.paragraphs if p.text == match]
            occurrence = operation.get('occurrence')
            if not candidates: raise ValueError('找不到标题: ' + match)
            if len(candidates) != 1 and occurrence is None:
                raise ValueError('标题重复，必须显式指定occurrence，未猜测修改: ' + match)
            occurrence = 1 if occurrence is None else positive_index(occurrence, 'occurrence', len(candidates))
            replace_paragraph_text(candidates[occurrence - 1], operation['text'])
            changes += 1
            details.append({'type': kind, 'match': match, 'occurrence': occurrence, 'changes': 1})
        elif kind == 'cell':
            table_index = positive_index(operation.get('table'), 'table', len(doc.tables))
            table = doc.tables[table_index - 1]
            row = positive_index(operation.get('row'), 'row', len(table.rows))
            column = positive_index(operation.get('column'), 'column', len(table.columns))
            if 'text' not in operation: raise ValueError('cell操作须含text')
            cell = table.cell(row - 1, column - 1)
            replace_paragraph_text(cell.paragraphs[0], operation['text'])
            for extra in list(cell.paragraphs[1:]): cell._tc.remove(extra._p)
            changes += 1
            details.append({'type': kind, 'table': table_index, 'row': row, 'column': column, 'changes': 1})
        elif kind == 'replace':
            find = operation.get('find')
            if not isinstance(find, str) or not find: raise ValueError('replace操作须含非空find')
            scope = operation.get('scope', 'body')
            if scope not in ('body', 'all'): raise ValueError('replace.scope仅支持body/all')
            replacement = str(operation.get('replace', ''))
            count = sum(replace_runs(p, find, replacement) for p in unique_paragraphs(doc, scope))
            if count == 0 and not allow_noop:
                raise ValueError('目标范围未找到find文字，未生成输出: ' + find)
            changes += count
            details.append({'type': kind, 'scope': scope, 'changes': count})
        else:
            raise ValueError('未知docx_patch操作类型: ' + str(kind))
    if changes == 0 and not data.get('allowNoop', False):
        raise ValueError('没有实际修改，未生成输出；如确需空操作请显式allowNoop')
    save_atomic(doc)
    print(json.dumps({'file': out, 'changes': changes, 'operations': details,
                      'sourceUnchanged': True, 'visualVerified': False}, ensure_ascii=False))
    print('Word局部修改已另存；请docx_review检查结构，再office_preview逐页视觉复核。')
elif action == 'docx_review':
    from docx import Document
    doc = Document(src)
    rules = data.get('rules', {})
    if not isinstance(rules, dict): raise ValueError('rules须为对象')
    issues, paragraph_rows, headings = [], [], []
    previous_level = 0
    required_fonts = rules.get('requiredFonts', [])
    if not isinstance(required_fonts, list) or any(not isinstance(v, str) or not v for v in required_fonts):
        raise ValueError('requiredFonts须为非空字体名数组')
    body_size = rules.get('bodyFontSizePt')
    if body_size is not None: body_size = configured_number(body_size, 'bodyFontSizePt', 1, 200)
    date_pattern = rules.get('datePattern')
    if date_pattern is not None: re.compile(date_pattern)
    locations = []
    for index, p in enumerate(doc.paragraphs, 1):
        location = '正文段落%d' % index
        locations.append((location, p))
        paragraph_rows.append({'index': index, 'style': p.style.name, 'text': p.text})
        match = re.match(r'^(?:Heading|标题)\s+([1-9])$', p.style.name or '')
        if match:
            level = int(match.group(1))
            headings.append({'index': index, 'level': level, 'text': p.text})
            if previous_level and level > previous_level + 1:
                issues.append({'code': 'heading_level_jump', 'location': location,
                               'message': '标题从%d级跳到%d级' % (previous_level, level)})
            previous_level = level
    for ti, table in enumerate(doc.tables, 1):
        for ri, row in enumerate(table.rows, 1):
            for ci, cell in enumerate(row.cells, 1):
                for pi, p in enumerate(cell.paragraphs, 1):
                    locations.append(('表%d行%d列%d段%d' % (ti, ri, ci, pi), p))
    for section_index, section in enumerate(doc.sections, 1):
        for name, container in (('页眉', section.header), ('页脚', section.footer)):
            for pi, p in enumerate(container.paragraphs, 1):
                locations.append(('节%d%s段%d' % (section_index, name, pi), p))
    seen = set()
    for location, p in locations:
        if p._p in seen: continue
        seen.add(p._p)
        if re.search(r'\{\{[^}]+\}\}', p.text):
            issues.append({'code': 'unresolved_placeholder', 'location': location, 'message': p.text[:300]})
        if date_pattern:
            for date_text in re.findall(r'\d{4}(?:年|[-/.])\d{1,2}(?:月|[-/.])\d{1,2}日?', p.text):
                if not re.fullmatch(date_pattern, date_text):
                    issues.append({'code': 'date_format', 'location': location, 'message': '日期格式不符合规则: ' + date_text})
        is_heading = bool(re.match(r'^(?:Heading|标题)\s+[1-9]$', p.style.name or ''))
        for run in p.runs:
            if required_fonts and run.font.name and run.font.name not in required_fonts:
                issues.append({'code': 'font', 'location': location,
                               'message': '显式字体%s不在允许清单' % run.font.name})
            if body_size is not None and not is_heading and run.font.size is not None:
                actual = run.font.size.pt
                if abs(actual - body_size) > 0.01:
                    issues.append({'code': 'font_size', 'location': location,
                                   'message': '显式正文字号%gPt，应为%gPt' % (actual, body_size)})
    full_text = '\n'.join(p.text for _, p in locations)
    attachments = rules.get('requiredAttachments', [])
    if not isinstance(attachments, list): raise ValueError('requiredAttachments须为文字数组')
    missing_attachments = [str(item) for item in attachments if str(item) not in full_text]
    for item in missing_attachments:
        issues.append({'code': 'missing_attachment_reference', 'location': '全文',
                       'message': '未找到附件/材料引用: ' + item})
    result = {'file': src, 'paragraphs': paragraph_rows[:2000],
              'paragraphsTruncated': len(paragraph_rows) > 2000, 'headings': headings,
              'tables': [{'table': i, 'rows': len(t.rows), 'columns': len(t.columns)}
                         for i, t in enumerate(doc.tables, 1)],
              'issues': issues[:1000], 'issuesTruncated': len(issues) > 1000,
              'issueCount': len(issues), 'missingAttachments': missing_attachments,
              'inheritedFormattingNotEvaluated': True,
              'structuralOnly': True, 'visualVerified': False}
    print(json.dumps(result, ensure_ascii=False))
    print('规范检查只评估文档结构与显式run格式；继承样式、文本框、分页、遮挡和最终视觉仍须Office预览复核。')
elif action == 'docx_format':
    from docx import Document
    from docx.shared import Cm, Pt
    doc = Document(src)
    if not data: raise ValueError('docx_format须显式提供page/body/headings/table至少一项配置')
    changed = {'page': 0, 'body': 0, 'headings': 0, 'table': 0}
    page = data.get('page', {})
    if not isinstance(page, dict): raise ValueError('page须为对象')
    margin = page.get('marginCm')
    if margin is not None: margin = configured_number(margin, 'marginCm', 0, 20)
    for section in doc.sections:
        if margin is not None:
            section.top_margin = section.bottom_margin = section.left_margin = section.right_margin = Cm(margin)
        for key, attr in (('topCm', 'top_margin'), ('bottomCm', 'bottom_margin'),
                          ('leftCm', 'left_margin'), ('rightCm', 'right_margin')):
            if key in page: setattr(section, attr, Cm(configured_number(page[key], key, 0, 20)))
        if 'widthCm' in page: section.page_width = Cm(configured_number(page['widthCm'], 'widthCm', 5, 100))
        if 'heightCm' in page: section.page_height = Cm(configured_number(page['heightCm'], 'heightCm', 5, 100))
        if page: changed['page'] += 1
    def apply_paragraph(p, config):
        font = config.get('font')
        size = configured_number(config['sizePt'], 'sizePt', 1, 200) if 'sizePt' in config else None
        for run in p.runs: set_run_font(run, font, size, config.get('bold'))
        fmt = p.paragraph_format
        if 'lineSpacing' in config: fmt.line_spacing = configured_number(config['lineSpacing'], 'lineSpacing', 0.5, 5)
        if 'lineSpacingPt' in config: fmt.line_spacing = Pt(configured_number(config['lineSpacingPt'], 'lineSpacingPt', 1, 200))
        if 'firstLineIndentCm' in config: fmt.first_line_indent = Cm(configured_number(config['firstLineIndentCm'], 'firstLineIndentCm', -10, 20))
        if 'alignment' in config:
            from docx.enum.text import WD_ALIGN_PARAGRAPH
            values = {'left': WD_ALIGN_PARAGRAPH.LEFT, 'center': WD_ALIGN_PARAGRAPH.CENTER,
                      'right': WD_ALIGN_PARAGRAPH.RIGHT, 'justify': WD_ALIGN_PARAGRAPH.JUSTIFY}
            if config['alignment'] not in values: raise ValueError('alignment仅支持left/center/right/justify')
            p.alignment = values[config['alignment']]
        if 'numberingStyle' in config:
            style_name = str(config['numberingStyle'])
            if style_name not in doc.styles: raise ValueError('编号样式不存在: ' + style_name)
            p.style = doc.styles[style_name]
    body = data.get('body', {})
    if not isinstance(body, dict): raise ValueError('body须为对象')
    if body:
        for p in doc.paragraphs:
            if not re.match(r'^(?:Heading|标题)\s+[1-9]$', p.style.name or ''):
                apply_paragraph(p, body)
                changed['body'] += 1
        normal = doc.styles['Normal']
        if 'font' in body: normal.font.name = str(body['font'])
        if 'sizePt' in body: normal.font.size = Pt(configured_number(body['sizePt'], 'sizePt', 1, 200))
    heading_rules = data.get('headings', {})
    if not isinstance(heading_rules, dict): raise ValueError('headings须为对象')
    for p in doc.paragraphs:
        match = re.match(r'^(?:Heading|标题)\s+([1-9])$', p.style.name or '')
        if match and str(match.group(1)) in heading_rules:
            config = heading_rules[str(match.group(1))]
            if not isinstance(config, dict): raise ValueError('每级标题配置须为对象')
            apply_paragraph(p, config)
            changed['headings'] += 1
    table = data.get('table', {})
    if not isinstance(table, dict): raise ValueError('table须为对象')
    if table:
        if 'style' in table:
            if table['style'] not in doc.styles: raise ValueError('表格样式不存在: ' + str(table['style']))
            for item in doc.tables: item.style = table['style']
        for item in doc.tables:
            for row in item.rows:
                for cell in row.cells:
                    for p in paragraphs(cell):
                        apply_paragraph(p, table)
                        changed['table'] += 1
    save_atomic(doc)
    print(json.dumps({'file': out, 'changed': changed, 'semanticEmphasisPreserved': True,
                      'sourceUnchanged': True, 'visualVerified': False}, ensure_ascii=False))
    print('已按显式配置排版；未默认清除粗体/斜体。请office_preview逐页复核分页、字体替换和表格。')
elif action == 'docx_validate':
    from docx import Document
    doc = Document(src)
    text = [p.text for p in all_paragraphs(doc)]
    placeholders = [s for s in text if re.search(r'\{\{[^}]+\}\}', s)]
    result = {'file': src, 'paragraphs': len(doc.paragraphs), 'tables': len(doc.tables),
              'sections': len(doc.sections), 'unresolvedPlaceholderParagraphs': len(placeholders),
              'unverifiedParagraphs': sum('待核实' in s for s in text),
              'headings': [{'text': p.text, 'style': p.style.name} for p in doc.paragraphs if p.style.name.startswith('Heading')],
              'visualVerified': False, 'placeholderSample': placeholders[:20]}
    state_path = opt.get('statePath', '')
    if state_path and os.path.isfile(state_path):
        with open(state_path, encoding='utf-8') as f: state = json.load(f)
        with open(src, 'rb') as f: digest = hashlib.sha256(f.read()).hexdigest()
        result['stateMatchesCurrentFile'] = digest == state.get('artifactSha256')
        result['registeredEvidenceCount'] = len(state.get('evidence', []))
    print(json.dumps(result, ensure_ascii=False))
    print('结构检查不保证排版、引用真实性或事实准确；源文件/页码/表行需实际核对，特殊文本框/脚注等仍需视觉复核。')
else:
    raise ValueError('未知Office动作')
