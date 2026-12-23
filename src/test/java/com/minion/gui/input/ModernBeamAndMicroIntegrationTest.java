package com.minion.gui.input;

import com.minion.core.agent.Session;
import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.gui.chat.CollapsibleText;
import com.minion.gui.config.UiConfig;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import com.minion.gui.theme.UiStyle;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 05 流光在 InputView 的包装与开关/classic 回退、04 手动折叠微交互触发测试。 */
public class ModernBeamAndMicroIntegrationTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static final List<InputView> createdViews = new ArrayList<InputView>();
    private String savedStyle, savedBeam, savedMicro, savedMotion;

    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
        Platform.setImplicitExit(false);
    }

    @Before public void setUp() {
        savedStyle = System.getProperty(UiStyle.PROPERTY);
        savedBeam = System.getProperty(UiConfig.SYS_BEAM);
        savedMicro = System.getProperty(UiConfig.SYS_MICRO_MOTION);
        savedMotion = System.getProperty("minion.animations");
        System.setProperty(UiStyle.PROPERTY, "modern");
        System.setProperty(UiConfig.SYS_BEAM, "true");
        System.setProperty(UiConfig.SYS_MICRO_MOTION, "true");
        UiStyle.reload();
    }

    @After public void tearDown() throws Exception {
        List<InputView> copy = new ArrayList<InputView>(createdViews);
        createdViews.clear();
        fx(() -> { for (InputView v : copy) v.disposeBeam(); return null; });
        for (InputView v : copy) {
            Object pool = fieldOf(v, "filePool");
            if (pool instanceof ExecutorService) ((ExecutorService) pool).shutdownNow();
        }
        restore(UiStyle.PROPERTY, savedStyle);
        restore(UiConfig.SYS_BEAM, savedBeam);
        restore(UiConfig.SYS_MICRO_MOTION, savedMicro);
        restore("minion.animations", savedMotion);
        UiStyle.reload();
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    private static <T> T fx(Callable<T> task) throws Exception {
        FutureTask<T> future = new FutureTask<T>(task);
        Platform.runLater(future);
        return future.get(30, TimeUnit.SECONDS);
    }

    private static Object fieldOf(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private InputView newInputView() throws Exception {
        Path root = temp.newFolder().toPath();
        Files.write(root.resolve("workspace.json"), "{\"workspaces\":[]}".getBytes(StandardCharsets.UTF_8));
        Config config = Config.load(root);
        SessionManager manager = new SessionManager(request -> ConfirmUi.Decision.REJECT, config, root,
                WorkspaceManager.load(root), ModelManager.load(root), Collections.emptyList(), null, null) {
            @Override public String currentWorkspaceDir() { return null; }
        };
        InputView view = fx(() -> new InputView(manager, config));
        createdViews.add(view);
        return view;
    }

    @Test public void modernBeamWrapsFrameOutsideAskAndKeepsBottomRowOrder() throws Exception {
        InputView view = newInputView();
        fx(() -> {
            assertTrue(view.isBeamEnabled());
            FlowBeamBorder beam = view.getFlowBeam();
            assertNotNull(beam);
            assertEquals("v2-beam-host 装饰宿主样式类", true, beam.getStyleClass().contains("v2-beam-host"));
            assertTrue(beam.getStyleClass().contains("flow-beam-border"));
            Object frame = fieldOf(view, "frame");
            assertSame("FlowBeamBorder 内容仍是原 frame 实例", frame, beam.getContent());
            assertSame("content 父节点切到包装宿主，不做运行时拆挂", beam, ((Node) frame).getParent());
            assertTrue("边框绘制层穿透鼠标", beam.getChildren().get(beam.getChildren().size() - 1).isMouseTransparent());

            VBox shell = (VBox) fieldOf(view, "composerShell");
            assertTrue("包装宿主在 composerShell 内", shell.getChildren().contains(beam));
            assertEquals("问答卡仍在 composerShell 第 0 位、光束宿主在第 1 位",
                    1, shell.getChildren().indexOf(beam));
            assertEquals(0, shell.getChildren().indexOf(fieldOf(view, "askCard")));

            HBox bottomRow = (HBox) fieldOf(view, "bottomRow");
            assertSame(fieldOf(view, "sendButton"), bottomRow.getChildren().get(bottomRow.getChildren().size() - 1));
            assertEquals("bottomRow 原 5 个基础子节点未被插入", 5, bottomRow.getChildren().size());

            view.setBeamState(FlowBeamBorder.BeamState.WAITING);
            assertEquals(FlowBeamBorder.BeamState.WAITING, beam.getState());
            assertFalse(beam.isAnimating());
            view.setBeamState(FlowBeamBorder.BeamState.IDLE);
            assertEquals(FlowBeamBorder.BeamState.IDLE, beam.getState());
            view.setBeamAllowed(false);
            assertFalse(beam.isBeamAllowed());
            view.setBeamAllowed(true);
            return null;
        });
    }

    @Test public void beamDisabledOrClassicSkipsWrapperCompletely() throws Exception {
        System.setProperty(UiConfig.SYS_BEAM, "false");
        InputView offView = newInputView();
        fx(() -> {
            assertFalse(offView.isBeamEnabled());
            assertNull(offView.getFlowBeam());
            assertTrue(((VBox) fieldOf(offView, "composerShell")).getChildren().contains(fieldOf(offView, "frame")));
            return null;
        });

        System.setProperty(UiConfig.SYS_BEAM, "true");
        System.setProperty(UiStyle.PROPERTY, "classic");
        UiStyle.reload();
        InputView classicView = newInputView();
        fx(() -> {
            assertNull(classicView.getFlowBeam());
            assertFalse(classicView.isBeamEnabled());
            assertFalse(((Node) fieldOf(classicView, "frame")).getStyleClass().contains("v2-input-capsule"));
            VBox shell = (VBox) fieldOf(classicView, "composerShell");
            assertSame(fieldOf(classicView, "frame"), shell.getChildren().get(1));
            return null;
        });
    }

    @Test public void collapsibleTextManualClickTogglesAndReducedMotionLandsAtOpacityOne() throws Exception {
        System.setProperty("minion.animations", "reduced");
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 80; i++) longText.append("abcdefgh");
        CollapsibleText ct = fx(() -> new CollapsibleText("思考摘要", longText.toString(), false));
        assertFalse(ct.isExpanded());

        HBox toggle = null;
        for (Node child : ct.getChildren()) if (child instanceof HBox) toggle = (HBox) child;
        assertNotNull(toggle);
        final HBox summaryRow = toggle;
        final Field paneField = CollapsibleText.class.getDeclaredField("textPane");
        paneField.setAccessible(true);
        final Node bodyPane = (Node) paneField.get(ct);
        fx(() -> {
            summaryRow.fireEvent(new MouseEvent(MouseEvent.MOUSE_CLICKED, 10, 5, 10, 5,
                    MouseButton.PRIMARY, 1, false, false, false, false, true, false, false, false, false, true, null));
            assertTrue("用户手点摘要展开", ct.isExpanded());
            assertEquals("reduced/完成态落位 opacity=1，无残留半透明", 1.0, bodyPane.getOpacity(), 1e-6);
            return null;
        });

        // classic 分支手点仍正常切换、不播装饰
        System.setProperty(UiStyle.PROPERTY, "classic");
        UiStyle.reload();
        fx(() -> {
            summaryRow.fireEvent(new MouseEvent(MouseEvent.MOUSE_CLICKED, 10, 5, 10, 5,
                    MouseButton.PRIMARY, 1, false, false, false, false, true, false, false, false, false, true, null));
            assertFalse(ct.isExpanded());
            assertEquals(1.0, bodyPane.getOpacity(), 1e-6);
            return null;
        });
    }
}
