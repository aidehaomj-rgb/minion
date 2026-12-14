package acme.risk;

/** risk 模块的第 016 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod016 {
    static void register() {
        registry.registerHandler("HK-0645", Mod016::onEvent1);
        registry.registerHandler("HK-0698", Mod016::onEvent2);
        registry.registerHandler("HK-0751", Mod016::onEvent3);
        registry.registerHandler("HK-0804", Mod016::onEvent4);
        registry.registerHandler("HK-0857", Mod016::onEvent5);
        registry.registerHandler("HK-0910", Mod016::onEvent6);
        registry.registerHandler("HK-0963", Mod016::onEvent7);
        registry.registerHandler("HK-1016", Mod016::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("risk", "Mod016", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("risk", "Mod016", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("risk", "Mod016", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("risk", "Mod016", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("risk", "Mod016", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("risk", "Mod016", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("risk", "Mod016", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("risk", "Mod016", event);
    }

}
