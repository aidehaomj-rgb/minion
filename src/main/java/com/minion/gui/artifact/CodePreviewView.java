package com.minion.gui.artifact;

import com.minion.gui.chat.CodeHighlighter;
import com.minion.gui.theme.Theme;
import javafx.collections.FXCollections;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;

import java.util.*;

/** Virtualized read-only source viewer with line numbers and lightweight highlighting. */
public final class CodePreviewView extends VBox {
    private static final int MAX_LINES=10000;
    /** 行高固定 20px：超过这个长度的行换行后只看得到开头，要标出来 */
    private static final int LONG_LINE_CHARS=2000;
    private final ListView<Line> list=new ListView<Line>();
    private final Label position=new Label();
    private final Label notice=new Label();

    public CodePreviewView(String source,String format){
        getStyleClass().add("code-preview");
        String[] raw=(source==null?"":source).split("\\r?\\n",-1);
        int limit=Math.min(raw.length,MAX_LINES);
        List<Line> lines=new ArrayList<Line>(limit);
        for(int i=0;i<limit;i++)lines.add(new Line(i+1,raw[i]));
        // 上游的字符/字节截断都会提示，这里的行数上限以前是悄悄砍掉的
        List<String> notes=new ArrayList<String>();
        int total=raw.length-(raw.length>0&&raw[raw.length-1].isEmpty()?1:0);   // 末尾换行后的空串不算一行
        if(total>MAX_LINES)notes.add("只显示前 "+MAX_LINES+" 行，共 "+total+" 行");
        int longLines=0;
        for(int i=0;i<limit;i++)if(raw[i].length()>LONG_LINE_CHARS)longLines++;
        if(longLines>0)notes.add(longLines+" 行超长，只显示每行开头");
        notice.getStyleClass().add("artifact-meta");
        if(!notes.isEmpty()){
            notice.setText(String.join("；",notes)+"；「复制」可得完整内容");
            notice.setTooltip(new Tooltip(notice.getText()));
        }
        list.setItems(FXCollections.observableArrayList(lines));
        list.setCellFactory(v->new ListCell<Line>(){
            @Override protected void updateItem(Line line,boolean empty){
                super.updateItem(line,empty);
                setText(null);setGraphic(null);
                if(empty||line==null)return;
                setTooltip(line.text.length()>LONG_LINE_CHARS
                        ?new Tooltip("该行共 "+line.text.length()+" 字符，只显示开头；「复制」可得完整内容"):null);
                Label number=new Label(String.valueOf(line.number));
                number.getStyleClass().add("code-line-number");
                number.setMinWidth(48);number.setAlignment(Pos.TOP_RIGHT);
                TextFlow code=new TextFlow();
                CodeHighlighter.Result result=CodeHighlighter.highlight(format,line.text);
                for(CodeHighlighter.Token token:result.tokens){
                    Text part=new Text(token.text);
                    part.getStyleClass().addAll("md-code-token",tokenClass(token.kind));
                    code.getChildren().add(part);
                }
                if(code.getChildren().isEmpty())code.getChildren().add(new Text(" "));
                HBox row=new HBox(8,number,code);
                row.getStyleClass().add("code-line-row");
                HBox.setHgrow(code,Priority.ALWAYS);
                row.setAlignment(Pos.TOP_LEFT);
                setGraphic(row);
            }
        });
        list.setFixedCellSize(20);
        VBox.setVgrow(list,Priority.ALWAYS);
        Button copy=new Button("复制");
        copy.setTooltip(new Tooltip("复制完整源码"));
        copy.setOnAction(e->{
            ClipboardContent content=new ClipboardContent();content.putString(source==null?"":source);
            Clipboard.getSystemClipboard().setContent(content);
        });
        Button jump=new Button("转到行");
        jump.setOnAction(e->{
            TextInputDialog dialog=new TextInputDialog("1");
            dialog.setHeaderText("跳转行号");
            Theme.style(dialog);
            dialog.showAndWait().ifPresent(value->{
                try{goToLine(Integer.parseInt(value.trim()));}catch(NumberFormatException ignored){ }
            });
        });
        position.getStyleClass().add("artifact-meta");
        Region spacer=new Region();HBox.setHgrow(spacer,Priority.ALWAYS);
        HBox tools=new HBox(8,new Label((format==null?"text":format).toUpperCase(Locale.ROOT)),
                position,notice,spacer,jump,copy);
        tools.setAlignment(Pos.CENTER_LEFT);
        list.getSelectionModel().selectedItemProperty().addListener((o,a,b)->{
            if(b!=null)position.setText("L"+b.number);
        });
        getChildren().addAll(tools,list);
    }

    /** 截断/超长行提示（没有就 null），供测试 */
    String noticeText(){return notice.getText();}

    public void goToLine(int oneBased){
        if(list.getItems().isEmpty())return;
        int index=Math.max(0,Math.min(list.getItems().size()-1,oneBased-1));
        list.scrollTo(Math.max(0,index-4));
        list.getSelectionModel().select(index);
        list.getFocusModel().focus(index);
    }

    static String tokenClass(CodeHighlighter.Kind kind){
        return "md-token-"+kind.name().toLowerCase(Locale.ROOT).replace('_','-');
    }
    private static final class Line{
        final int number;final String text;
        Line(int number,String text){this.number=number;this.text=text;}
    }
}
