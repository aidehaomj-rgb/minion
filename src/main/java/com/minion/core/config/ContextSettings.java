package com.minion.core.config;

import com.minion.core.context.ContextManager;

/** Strict parsing shared by model settings validation and trigger preview. Stored ratio stays 0..1. */
public final class ContextSettings {
    public final int window, output, keep, stable;
    public final double ratio;
    private ContextSettings(int window, int output, int keep, double ratio, int stable) {
        this.window=window;this.output=output;this.keep=keep;this.ratio=ratio;this.stable=stable;
    }
    public static ContextSettings parse(String window, String percent, String output, String keep) {
        return parse(window,percent,output,keep,"0");
    }
    /** stable 留空 = 默认（0）：默认 150K 与比例线取小；填了 = 用户按模型指定的自动压缩点。
     *  percent 是模型里存的压缩比例（界面已不直接编辑它），这里只校验合法性 */
    public static ContextSettings parse(String window, String percent, String output, String keep, String stable) {
        try {
            int w=Integer.parseInt(window.trim()), o=Integer.parseInt(output.trim()), k=Integer.parseInt(keep.trim());
            int s=stable==null||stable.trim().isEmpty()?0:Integer.parseInt(stable.trim());
            double p=Double.parseDouble(percent.trim());
            if(w<8192) throw new IllegalArgumentException("上下文窗口至少8192 token");
            if(o<256 || o>65536 || o>=w) throw new IllegalArgumentException("单次输出需为256~65536 token，且小于上下文窗口");
            if(Double.isNaN(p)||Double.isInfinite(p)||p<=0||p>100) throw new IllegalArgumentException("模型里存的压缩比例不合法（应为 1～100 的百分比），请到设置里重新保存这个模型");
            if(k<0) throw new IllegalArgumentException("保留近期消息数不能为负数");
            if(s!=0 && (s<ContextManager.MIN_EXPLICIT_TRIGGER || s>=w)) throw new IllegalArgumentException("自动压缩点请留空（默认150K）或填 "+ContextManager.MIN_EXPLICIT_TRIGGER+" 到上下文窗口之间的整数");
            return new ContextSettings(w,o,k,p/100.0,s);
        } catch(NumberFormatException e) {
            throw new IllegalArgumentException("上下文窗口、单次输出、保留消息数和自动压缩点请填写整数（自动压缩点也可以留空）");
        }
    }
    /** 实际自动压缩线：与运行时同一个算法（见 ContextManager.triggerLine） */
    public int triggerTokens() { return ContextManager.triggerLine(window,ratio,output,stable); }
    /** 填了有效的自动压缩点（否则按留空处理，与运行时口径一致） */
    public boolean explicit() { return stable>=ContextManager.MIN_EXPLICIT_TRIGGER; }
    /** 用户填的自动压缩点是否被「窗口 − 输出余量」封顶 */
    public boolean capped() { return explicit() && triggerTokens()<stable; }

    /** 某个模型现在的自动压缩线（模型列表右侧显示用）；窗口没填的手改条目按默认 150K 显示 */
    public static int lineOf(ModelConfig mc) {
        if(mc==null||mc.maxContextTokens<=0) return ContextManager.DEFAULT_SOFT_TRIGGER_TOKENS;
        return ContextManager.triggerLine(mc.maxContextTokens,mc.compressThreshold,mc.maxOutputTokens,mc.stableContextTokens);
    }

    /** 150000 → "150K"；104857 → "约 105K"；24576 → "约 24.6K"；20050 → "约 20.1K" */
    public static String shortTokens(int tokens) {
        if(tokens%1000==0) return (tokens/1000)+"K";
        double k=tokens/1000.0;
        if(k>=100) return "约 "+Math.round(k)+"K";
        long tenths=Math.round(k*10);
        return "约 "+(tenths%10==0?String.valueOf(tenths/10):tenths/10+"."+tenths%10)+"K";
    }
}
