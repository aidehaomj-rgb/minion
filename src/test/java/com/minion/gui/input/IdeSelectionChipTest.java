package com.minion.gui.input;

import com.minion.core.bridge.IdeBridge;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** 路线图 T22：IDE 当前选区 → 上下文胶囊（纯模型，不需要 JavaFX）。 */
public class IdeSelectionChipTest {
    @Test public void aSelectionBecomesAFencedBlockWithItsFileAndLines() {
        InputChip chip = InputChip.selectionChip("D:\\work\\src\\Main.java", 10, 24, "class Main {\n}");
        assertEquals(InputChip.Type.SELECTION, chip.type);
        assertEquals("```D:/work/src/Main.java:10-24\nclass Main {\n}\n```", chip.content);
        assertEquals("IDE 选区：Main.java 第 10–24 行", chip.display);
        List<InputChip> chips = new ArrayList<InputChip>(Arrays.asList(chip, InputChip.textChip(InputChip.Type.COMMAND, "/plan")));
        assertEquals("```D:/work/src/Main.java:10-24\nclass Main {\n}\n``` /plan 解释一下这段代码",
                InputChip.compose(chips, "解释一下这段代码"));
        assertEquals("只有一个光标时也保留文件与行号", "```a.py:5-5\n\n```", InputChip.selectionChip("a.py", 5, 5, "").content);
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 7000; i++) big.append('x');
        assertTrue(InputChip.selectionChip("a.txt", 1, 1, big.toString()).content.length() < 6100 + 30);
    }

    @Test public void theHintRowNamesTheFileAndTheLineRange() {
        assertEquals("IDE 当前没有选区", InputView.ideSelectionText(null));
        assertEquals("IDE 当前没有选区", InputView.ideSelectionText(new IdeBridge.Selection("", 0, 0, 0, 0, "")));
        assertEquals("IDE 当前选区：Main.java 第 10 行 · 11 字符",
                InputView.ideSelectionText(new IdeBridge.Selection("D:/w/src/Main.java", 10, 1, 10, 12, "class Main ")));
        assertEquals("IDE 当前选区：a.py 第 3–9 行 · 0 字符", InputView.ideSelectionText(new IdeBridge.Selection("/w/a.py", 3, 1, 9, 1, "")));
    }
}
