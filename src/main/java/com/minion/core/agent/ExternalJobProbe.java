package com.minion.core.agent;

/**
 * 外部任务提供方的只读核验：拿账本里保存的外部实例号去提供方查一次，把它报告的状态折成四态。
 * 实现方只读：不重连、不重试、不取消、不确认、不提交；查不清的一律 {@link #UNVERIFIABLE}，也不向调用方抛异常。
 */
public interface ExternalJobProbe {
    String CONFIRMED_DONE="confirmed_done",CONFIRMED_NOT_STARTED="confirmed_not_started",
            STILL_RUNNING="still_running",UNVERIFIABLE="unverifiable";

    /**
     * @param externalInstanceId 账本里保存的提供方实例号；不是地址，也不是本机 PID
     * @param jobKind 账本里的作业种类，留给按种类区分查询方式的提供方
     */
    Result probe(String externalInstanceId,String jobKind);

    /** 不可变。providerState 是提供方自己的状态原文，只给人看、不参与判定：去掉了 ISO 控制字符、双向文本和零宽字符，
     *  再去掉首尾空白，最多 80 个字符（没有就是空串）。 */
    final class Result {
        public static final int MAX_PROVIDER_STATE_CHARS=80;
        public final String state,providerState,reason;
        public final long observedAt;

        private Result(String state,String providerState,String reason,long observedAt){
            this.state=state;this.providerState=providerState;this.reason=reason;this.observedAt=observedAt;
        }

        /** 四态之外的 state 一律降为 unverifiable：实现方报错状态也不能让上层误当成已确认。 */
        public static Result of(String state,String providerState,String reason,long observedAt){
            boolean known=CONFIRMED_DONE.equals(state)||CONFIRMED_NOT_STARTED.equals(state)
                    ||STILL_RUNNING.equals(state)||UNVERIFIABLE.equals(state);
            return new Result(known?state:UNVERIFIABLE,clip(providerState),reason==null?"":reason,observedAt);
        }

        public static Result unverifiable(String reason,long observedAt){
            return of(UNVERIFIABLE,"",reason,observedAt);
        }

        private static String clip(String text){
            if(text==null)return "";
            StringBuilder kept=new StringBuilder(text.length());
            for(int at=0;at<text.length();){
                int cp=text.codePointAt(at);
                at+=Character.charCount(cp);
                if(!invisible(cp))kept.appendCodePoint(cp);
            }
            String trimmed=kept.toString().trim();
            if(trimmed.length()<=MAX_PROVIDER_STATE_CHARS)return trimmed;
            int end=MAX_PROVIDER_STATE_CHARS;
            if(Character.isHighSurrogate(trimmed.charAt(end-1)))end--;
            return trimmed.substring(0,end);
        }

        /** 不该回给人的字符：ISO 控制字符（U+0000 到 U+001F、U+007F 到 U+009F），以及 U+200B 到 U+200F、U+202A 到 U+202E、
         *  U+2060 到 U+2064、U+2066 到 U+2069、U+FEFF——零宽的看不见，双向文本会改变后面文字的显示顺序 */
        private static boolean invisible(int cp){
            if(Character.isISOControl(cp))return true;
            return cp>=0x200B&&cp<=0x200F||cp>=0x202A&&cp<=0x202E||cp>=0x2060&&cp<=0x2064||cp>=0x2066&&cp<=0x2069||cp==0xFEFF;
        }
    }
}
