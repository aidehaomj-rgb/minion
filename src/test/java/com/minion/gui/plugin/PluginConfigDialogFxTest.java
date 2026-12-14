package com.minion.gui.plugin;

import com.google.gson.JsonParser;
import com.minion.core.plugins.PluginConfigStore;
import com.minion.core.plugins.PluginUserConfig;
import com.minion.core.security.SecretStore;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.ComboBox;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TextInputControl;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP16，设置页的配置表单（不开真窗口）：窗口上只有配置项的元数据与「现在有没有设置」，敏感项是留空的密码框；
 * 留空 = 不动，填了才存，勾了清除才清除；非敏感项改了才存、清空回到默认值；不对的输入在落盘之前就拦下。
 */
public class PluginConfigDialogFxTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SECRET = "s3cr3t-value-XYZ";
    private static final String SCHEMA = "{\"apiKey\":{\"type\":\"string\",\"title\":\"访问令牌\",\"required\":true,\"sensitive\":true,"
            + "\"minLength\":8,\"description\":\"内网审计平台的令牌\"},"
            + "\"baseUrl\":{\"type\":\"string\",\"title\":\"服务地址\",\"default\":\"http://default/\",\"pattern\":\"^https?://\"},"
            + "\"retries\":{\"type\":\"integer\",\"title\":\"重试次数\",\"default\":3,\"minimum\":0,\"maximum\":10},"
            + "\"mode\":{\"type\":\"string\",\"title\":\"模式\",\"enum\":[\"fast\",\"deep\"],\"default\":\"fast\"},"
            + "\"verbose\":{\"type\":\"boolean\",\"title\":\"详细输出\",\"default\":true}}";

    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> c) throws Exception {
        FutureTask<T> f = new FutureTask<T>(c);
        Platform.runLater(f);
        try {
            return f.get(30, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof AssertionError) throw (AssertionError) cause;
            if (cause instanceof Exception) throw (Exception) cause;
            throw e;
        }
    }

    /** 按固定字节异或的假 DPAPI：不依赖系统的密钥库 */
    private static final class XorDpapi implements SecretStore.Dpapi {
        @Override public byte[] protect(byte[] plain) {
            byte[] out = new byte[plain.length];
            for (int i = 0; i < plain.length; i++) out[i] = (byte) (plain[i] ^ 0x5A);
            return out;
        }
        @Override public byte[] unprotect(byte[] blob) { return protect(blob); }
    }

    private PluginConfigStore store() throws IOException {
        Path root = tmp.newFolder("jar").toPath();
        return new PluginConfigStore(root.resolve(".minion/plugins/config"), new SecretStore(root, true, new XorDpapi()));
    }

    private static PluginUserConfig schema() throws IOException {
        return PluginUserConfig.parse(JsonParser.parseString(SCHEMA));
    }

    private static PluginConfigDialog.Line line(PluginConfigDialog.Sheet sheet, String key) {
        for (PluginConfigDialog.Line line : sheet.lines) if (line.field.key.equals(key)) return line;
        throw new AssertionError("表单上没有 " + key);
    }

    private static String allText(Node node) {
        StringBuilder out = new StringBuilder();
        collect(node, out);
        return out.toString();
    }

    private static void collect(Node node, StringBuilder out) {
        if (node instanceof TextInputControl) out.append(((TextInputControl) node).getText()).append('\n');
        else if (node instanceof javafx.scene.control.Label) out.append(((javafx.scene.control.Label) node).getText()).append('\n');
        else if (node instanceof javafx.scene.control.CheckBox) out.append(((javafx.scene.control.CheckBox) node).getText()).append('\n');
        if (node instanceof Parent) for (Node child : ((Parent) node).getChildrenUnmodifiable()) collect(child, out);
    }

    @Test public void theSheetShowsMetadataOnlyAndSensitiveItemsAreMasked() throws Exception {
        PluginConfigStore store = store();
        PluginUserConfig schema = schema();
        store.set("demo", schema, "apiKey", SECRET);
        PluginConfigForm.Model model = PluginConfigForm.describe("demo", schema, store);
        assertNull(model.problem);

        PluginConfigDialog.Sheet sheet = fx(() -> PluginConfigDialog.sheet(model));
        PluginConfigDialog.Line apiKey = line(sheet, "apiKey");
        assertTrue("敏感项是密码框", apiKey.text instanceof PasswordField);
        assertEquals("已保存的值不回到窗口上", "", fx(() -> apiKey.text.getText()));
        assertFalse("「清除」可用（已经设置过）", fx(() -> apiKey.clear.isDisable()));
        String text = fx(() -> allText(sheet.node));
        assertFalse("窗口上任何地方都没有密钥", text.contains(SECRET));
        assertTrue(text, text.contains("访问令牌 *"));
        assertTrue(text, text.contains("访问令牌（apiKey）：字符串，必填，敏感（值只存密钥库，不显示），至少 8 个字符。内网审计平台的令牌。现在：已设置"));
        assertEquals("非敏感项预填现在有效的值", "http://default/", fx(() -> line(sheet, "baseUrl").text.getText()));
        assertEquals("fast", fx(() -> line(sheet, "mode").choice.getValue()));
        assertTrue(fx(() -> line(sheet, "verbose").check.isSelected()));
        assertTrue(text, text.contains("重试次数（retries）：整数，可选，范围 0..10，默认值 3。现在：默认值: 3"));

        // 什么都没改：没有改动
        Map<String, String> inputs = fx(sheet::inputs);
        assertTrue(PluginConfigForm.plan(model, inputs, sheet.cleared()).isEmpty());
        // 敏感项留空 = 不动；填了才进改动（值不进 toString）
        fx(() -> { apiKey.text.setText("new-secret-value"); return null; });
        PluginConfigForm.Change change = PluginConfigForm.plan(model, fx(sheet::inputs), fx(sheet::cleared));
        assertEquals(1, change.values.size());
        assertEquals("new-secret-value", change.values.get("apiKey"));
        assertEquals("保存 [apiKey]，清除 []", change.toString());
        assertNull(PluginConfigForm.validate(model, change));
        assertEquals("已保存 demo 的 1 项配置、清除 0 项", PluginConfigForm.apply(store, model, change));
        assertEquals("new-secret-value", store.resolve("demo", schema).text("apiKey"));
    }

    @Test public void invalidInputIsCaughtBeforeAnythingIsStored() throws Exception {
        PluginConfigStore store = store();
        PluginUserConfig schema = schema();
        store.set("demo", schema, "apiKey", SECRET);
        PluginConfigForm.Model model = PluginConfigForm.describe("demo", schema, store);
        PluginConfigDialog.Sheet sheet = fx(() -> PluginConfigDialog.sheet(model));
        fx(() -> {
            line(sheet, "retries").text.setText("abc");
            line(sheet, "baseUrl").text.setText("ftp://x/");
            return null;
        });
        PluginConfigForm.Change change = PluginConfigForm.plan(model, fx(sheet::inputs), fx(sheet::cleared));
        String problem = PluginConfigForm.validate(model, change);
        assertNotNull(problem);
        assertTrue(problem, problem.equals("「服务地址」的值不对: 须符合 ^https?://"));
        assertEquals("核对不过就不落盘", "http://default/", store.resolve("demo", schema).text("baseUrl"));
        fx(() -> { line(sheet, "baseUrl").text.setText("http://intranet.example/"); return null; });
        change = PluginConfigForm.plan(model, fx(sheet::inputs), fx(sheet::cleared));
        assertEquals("「重试次数」的值不对: 须是整数", PluginConfigForm.validate(model, change));
        fx(() -> { line(sheet, "retries").text.setText("99"); return null; });
        change = PluginConfigForm.plan(model, fx(sheet::inputs), fx(sheet::cleared));
        assertEquals("「重试次数」的值不对: 不能大于 10", PluginConfigForm.validate(model, change));
        fx(() -> { line(sheet, "retries").text.setText("5"); return null; });
        change = PluginConfigForm.plan(model, fx(sheet::inputs), fx(sheet::cleared));
        assertNull(PluginConfigForm.validate(model, change));
        assertEquals("已保存 demo 的 2 项配置、清除 0 项", PluginConfigForm.apply(store, model, change));
        assertEquals("http://intranet.example/", store.resolve("demo", schema).text("baseUrl"));
        assertEquals("5", store.resolve("demo", schema).text("retries"));
    }

    @Test public void clearingFieldsGoesBackToDefaultsOrRemovesTheSecret() throws Exception {
        PluginConfigStore store = store();
        PluginUserConfig schema = schema();
        store.set("demo", schema, "apiKey", SECRET);
        store.set("demo", schema, "baseUrl", "http://intranet.example/");
        PluginConfigForm.Model model = PluginConfigForm.describe("demo", schema, store);

        // 非敏感项清空 = 回到默认值；枚举没存过、选空 = 不动；布尔取消勾选 = 存 false（默认是 true）
        PluginConfigDialog.Sheet sheet = fx(() -> PluginConfigDialog.sheet(model));
        fx(() -> {
            line(sheet, "baseUrl").text.setText("");
            line(sheet, "mode").choice.setValue("");
            line(sheet, "verbose").check.setSelected(false);
            return null;
        });
        PluginConfigForm.Change change = PluginConfigForm.plan(model, fx(sheet::inputs), fx(sheet::cleared));
        assertNull(PluginConfigForm.validate(model, change));
        assertEquals("已保存 demo 的 1 项配置、清除 1 项", PluginConfigForm.apply(store, model, change));
        assertEquals("默认值: http://default/", store.status("demo", schema).get("baseUrl"));
        assertEquals("默认值: fast", store.status("demo", schema).get("mode"));
        assertEquals("存成了明确的 false", "false", store.resolve("demo", schema).text("verbose"));

        // 敏感项勾「清除」：密钥条目和引用都没了；必填的它没了，配置又变成不齐
        PluginConfigForm.Model fresh = PluginConfigForm.describe("demo", schema, store);
        PluginConfigDialog.Sheet again = fx(() -> PluginConfigDialog.sheet(fresh));
        fx(() -> { line(again, "apiKey").clear.setSelected(true); return null; });
        change = PluginConfigForm.plan(fresh, fx(again::inputs), fx(again::cleared));
        assertEquals(1, change.cleared.size());
        assertEquals("已保存 demo 的 0 项配置、清除 1 项", PluginConfigForm.apply(store, fresh, change));
        assertTrue(store.stored("demo").secrets.isEmpty());
        String problem = store.problem("demo", schema);
        assertTrue(problem, problem.contains("缺少必填配置: apiKey"));
        List<String> files = new ArrayList<String>();
        Files.walkFileTree(tmp.getRoot().toPath().resolve("jar"), new java.nio.file.SimpleFileVisitor<Path>() {
            @Override public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                files.add(new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8));
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
        for (String content : files) assertFalse("密钥被清除后，任何文件里都没有它", content.contains(SECRET));
    }
}
