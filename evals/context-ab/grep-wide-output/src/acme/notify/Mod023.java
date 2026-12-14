package acme.notify;

/** notify 模块的第 023 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod023 {
    static void register() {
        registry.registerHandler("HK-0904", Mod023::onEvent1);
        registry.registerHandler("HK-0957", Mod023::onEvent2);
        registry.registerHandler("HK-1010", Mod023::onEvent3);
        registry.registerHandler("HK-1063", Mod023::onEvent4);
        registry.registerHandler("HK-1116", Mod023::onEvent5);
        registry.registerHandler("HK-1169", Mod023::onEvent6);
        registry.registerHandler("HK-1222", Mod023::onEvent7);
        registry.registerHandler("HK-1275", Mod023::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("notify", "Mod023", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("notify", "Mod023", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("notify", "Mod023", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("notify", "Mod023", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("notify", "Mod023", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("notify", "Mod023", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("notify", "Mod023", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("notify", "Mod023", event);
    }

}
