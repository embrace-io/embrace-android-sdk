package io.embrace.bytecode.config.arch

/**
 * The return type of a config method.
 */
enum class ReturnType(val descriptor: String) {
    Boolean("()Z"),
    Int("()I"),
    Long("()J"),
    String("()Ljava/lang/String;"),
    StringList("()Ljava/util/List;"),
    Map("()Ljava/util/Map;"),

    /**
     * An enum constant. The descriptor depends on which enum the method returns, so it is supplied
     * per method by [InstrumentedConfigMethod] rather than being fixed here.
     */
    Enum(""),
}
