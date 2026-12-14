package acme.report;

/** report 模块的第 011 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod011 {
    static void register() {
        registry.registerHandler("HX-9F31-Q7", Mod011::onEvent1);
        registry.registerHandler("HK-0513", Mod011::onEvent2);
        registry.registerHandler("HK-0566", Mod011::onEvent3);
        registry.registerHandler("HK-0619", Mod011::onEvent4);
        registry.registerHandler("HK-0672", Mod011::onEvent5);
        registry.registerHandler("HK-0725", Mod011::onEvent6);
        registry.registerHandler("HK-0778", Mod011::onEvent7);
        registry.registerHandler("HK-0831", Mod011::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("report", "Mod011", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("report", "Mod011", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("report", "Mod011", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("report", "Mod011", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("report", "Mod011", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("report", "Mod011", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("report", "Mod011", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("report", "Mod011", event);
    }

}
