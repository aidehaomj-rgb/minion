package acme.risk;

/** risk 模块的第 018 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod018 {
    static void register() {
        registry.registerHandler("HK-0719", Mod018::onEvent1);
        registry.registerHandler("HK-0772", Mod018::onEvent2);
        registry.registerHandler("HK-0825", Mod018::onEvent3);
        registry.registerHandler("HK-0878", Mod018::onEvent4);
        registry.registerHandler("HK-0931", Mod018::onEvent5);
        registry.registerHandler("HK-0984", Mod018::onEvent6);
        registry.registerHandler("HK-1037", Mod018::onEvent7);
        registry.registerHandler("HK-1090", Mod018::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("risk", "Mod018", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("risk", "Mod018", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("risk", "Mod018", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("risk", "Mod018", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("risk", "Mod018", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("risk", "Mod018", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("risk", "Mod018", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("risk", "Mod018", event);
    }

}
