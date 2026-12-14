package acme.settle;

/** settle 模块的第 006 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod006 {
    static void register() {
        registry.registerHandler("HK-0275", Mod006::onEvent1);
        registry.registerHandler("HK-0328", Mod006::onEvent2);
        registry.registerHandler("HK-0381", Mod006::onEvent3);
        registry.registerHandler("HK-0434", Mod006::onEvent4);
        registry.registerHandler("HK-0487", Mod006::onEvent5);
        registry.registerHandler("HK-0540", Mod006::onEvent6);
        registry.registerHandler("HK-0593", Mod006::onEvent7);
        registry.registerHandler("HK-0646", Mod006::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("settle", "Mod006", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("settle", "Mod006", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("settle", "Mod006", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("settle", "Mod006", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("settle", "Mod006", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("settle", "Mod006", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("settle", "Mod006", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("settle", "Mod006", event);
    }

}
