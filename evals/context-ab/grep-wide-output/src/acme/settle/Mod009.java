package acme.settle;

/** settle 模块的第 009 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod009 {
    static void register() {
        registry.registerHandler("HK-0386", Mod009::onEvent1);
        registry.registerHandler("HK-0439", Mod009::onEvent2);
        registry.registerHandler("HK-0492", Mod009::onEvent3);
        registry.registerHandler("HK-0545", Mod009::onEvent4);
        registry.registerHandler("HK-0598", Mod009::onEvent5);
        registry.registerHandler("HK-0651", Mod009::onEvent6);
        registry.registerHandler("HK-0704", Mod009::onEvent7);
        registry.registerHandler("HK-0757", Mod009::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("settle", "Mod009", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("settle", "Mod009", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("settle", "Mod009", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("settle", "Mod009", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("settle", "Mod009", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("settle", "Mod009", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("settle", "Mod009", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("settle", "Mod009", event);
    }

}
