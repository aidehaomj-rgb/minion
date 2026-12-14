package acme.notify;

/** notify 模块的第 024 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod024 {
    static void register() {
        registry.registerHandler("HK-0941", Mod024::onEvent1);
        registry.registerHandler("HK-0994", Mod024::onEvent2);
        registry.registerHandler("HK-1047", Mod024::onEvent3);
        registry.registerHandler("HK-1100", Mod024::onEvent4);
        registry.registerHandler("HK-1153", Mod024::onEvent5);
        registry.registerHandler("HK-1206", Mod024::onEvent6);
        registry.registerHandler("HK-1259", Mod024::onEvent7);
        registry.registerHandler("HK-1312", Mod024::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("notify", "Mod024", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("notify", "Mod024", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("notify", "Mod024", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("notify", "Mod024", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("notify", "Mod024", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("notify", "Mod024", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("notify", "Mod024", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("notify", "Mod024", event);
    }

}
