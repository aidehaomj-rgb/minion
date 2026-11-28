import com.minion.gui.dialog.SettingsDialog;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.*;

/** Exercise the real model settings form without displaying a native window.
 *  2026-11-28：表单只留一行「自动压缩点 (token)」（留空 = 默认 150K），百分比输入框已撤掉。 */
public final class VerifyV25Ui {
    public static void main(String[] args) throws Exception {
        new JFXPanel(); CountDownLatch done=new CountDownLatch(1); AtomicReference<Throwable> error=new AtomicReference<Throwable>();
        Platform.runLater(() -> {
            try {
                ModelConfig input=ModelManager.createDeepseek(); input.maxContextTokens=1000000; input.compressThreshold=0.8;
                java.lang.reflect.Method method=SettingsDialog.class.getDeclaredMethod("modelForm",ModelConfig.class); method.setAccessible(true);
                Dialog<ModelConfig> dialog=(Dialog<ModelConfig>)method.invoke(null,input);
                DialogPane pane=dialog.getDialogPane(); pane.applyCss(); pane.resize(pane.prefWidth(-1),pane.prefHeight(-1)); pane.layout();
                TextField trigger=(TextField)pane.lookup("#model-stable-context");
                TextField window=(TextField)pane.lookup("#model-context-window");
                Label preview=(Label)pane.lookup("#model-compression-preview");
                if(pane.lookup("#model-compression-percent")!=null) throw new AssertionError("percent field must be gone");
                if(!"".equals(trigger.getText())) throw new AssertionError("blank trigger means default");
                if(!preview.getText().contains("150,000")||!preview.getText().contains("留空")) throw new AssertionError(preview.getText());
                trigger.setText("180000");
                if(!preview.getText().contains("180,000")||preview.getText().contains("超过")) throw new AssertionError(preview.getText());
                ModelConfig saved=dialog.getResultConverter().call(ButtonType.OK);
                if(saved.stableContextTokens!=180000 || saved.compressThreshold!=0.8 || saved.maxContextTokens!=1000000) throw new AssertionError("Wrong persisted trigger");
                trigger.setText("abc"); ((Button)pane.lookupButton(ButtonType.OK)).fire();
                if(dialog.getResult()!=null || !preview.getText().contains("整数")) throw new AssertionError("Invalid value must not close/save");
                trigger.setText("995000");
                if(!preview.getText().contains("991,808")) throw new AssertionError(preview.getText());
                window.setText("131072"); trigger.setText("");
                if(!preview.getText().contains("104,857")) throw new AssertionError(preview.getText());
                System.out.println("Verified model settings layout: single trigger field, blank default, live preview, save and invalid-input guard");
                dialog.close();
            } catch(Throwable t) { error.set(t); }
            finally { done.countDown(); }
        });
        if(!done.await(25,TimeUnit.SECONDS)) throw new AssertionError("UI smoke timed out");
        if(error.get()!=null) {error.get().printStackTrace(); System.exit(1);}
        Platform.exit(); System.exit(0);
    }
}
