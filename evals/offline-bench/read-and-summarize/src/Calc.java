package demo;

/** 四则运算工具（示例代码，用于评测读代码任务） */
public class Calc {
    private int cache;

    /** 两数相加 */
    public int add(int a, int b) { return a + b; }

    /** 两数相减 */
    public int subtract(int a, int b) { return a - b; }

    /** 两数相乘 */
    public int multiply(int a, int b) { return a * b; }

    private void reset() { cache = 0; }
}
