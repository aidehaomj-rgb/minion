package acme.risk;

/** risk 模块的第 017 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod017 {
    static void register() {
        registry.registerHandler("HK-0682", Mod017::onEvent1);
        registry.registerHandler("HK-0735", Mod017::onEvent2);
        registry.registerHandler("HK-0788", Mod017::onEvent3);
        registry.registerHandler("HK-0841", Mod017::onEvent4);
        registry.registerHandler("HK-0894", Mod017::onEvent5);
        registry.registerHandler("HK-0947", Mod017::onEvent6);
        registry.registerHandler("HK-1000", Mod017::onEvent7);
        registry.registerHandler("HK-1053", Mod017::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("risk", "Mod017", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("risk", "Mod017", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("risk", "Mod017", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("risk", "Mod017", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("risk", "Mod017", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("risk", "Mod017", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("risk", "Mod017", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("risk", "Mod017", event);
    }

}
