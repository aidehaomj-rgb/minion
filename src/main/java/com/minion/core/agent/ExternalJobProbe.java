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

    /** 不可变。providerState 是提供方自己的状态原文（最多 80 个字符，没有就是空串），只给人看，不参与判定。 */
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
            String trimmed=text.trim();
            if(trimmed.length()<=MAX_PROVIDER_STATE_CHARS)return trimmed;
            int end=MAX_PROVIDER_STATE_CHARS;
            if(Character.isHighSurrogate(trimmed.charAt(end-1)))end--;
            return trimmed.substring(0,end);
        }
    }
}
