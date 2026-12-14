package acme.notify;

/** notify 模块的第 022 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod022 {
    static void register() {
        registry.registerHandler("HK-0867", Mod022::onEvent1);
        registry.registerHandler("HK-0920", Mod022::onEvent2);
        registry.registerHandler("HK-0973", Mod022::onEvent3);
        registry.registerHandler("HK-1026", Mod022::onEvent4);
        registry.registerHandler("HK-1079", Mod022::onEvent5);
        registry.registerHandler("HK-1132", Mod022::onEvent6);
        registry.registerHandler("HK-1185", Mod022::onEvent7);
        registry.registerHandler("HK-1238", Mod022::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("notify", "Mod022", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("notify", "Mod022", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("notify", "Mod022", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("notify", "Mod022", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("notify", "Mod022", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("notify", "Mod022", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("notify", "Mod022", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("notify", "Mod022", event);
    }

}
