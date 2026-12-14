package acme.risk;

/** risk 模块的第 020 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod020 {
    static void register() {
        registry.registerHandler("HK-0793", Mod020::onEvent1);
        registry.registerHandler("HK-0846", Mod020::onEvent2);
        registry.registerHandler("HK-0899", Mod020::onEvent3);
        registry.registerHandler("HK-0952", Mod020::onEvent4);
        registry.registerHandler("HK-1005", Mod020::onEvent5);
        registry.registerHandler("HK-1058", Mod020::onEvent6);
        registry.registerHandler("HK-1111", Mod020::onEvent7);
        registry.registerHandler("HK-1164", Mod020::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("risk", "Mod020", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("risk", "Mod020", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("risk", "Mod020", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("risk", "Mod020", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("risk", "Mod020", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("risk", "Mod020", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("risk", "Mod020", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("risk", "Mod020", event);
    }

}
