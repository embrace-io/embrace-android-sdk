package io.embrace.bytecode.config.arch

import io.embrace.bytecode.config.BooleanReturnValueMethodVisitor
import io.embrace.bytecode.config.EnumReturnValueMethodVisitor
import io.embrace.bytecode.config.IntReturnValueMethodVisitor
import io.embrace.bytecode.config.LongReturnValueMethodVisitor
import io.embrace.bytecode.config.MapReturnValueMethodVisitor
import io.embrace.bytecode.config.StringListReturnValueMethodVisitor
import io.embrace.bytecode.config.StringReturnValueMethodVisitor
import org.objectweb.asm.MethodVisitor

/**
 * Holds data on how a SDK config method should be instrumented with a configuration value.
 */
class InstrumentedConfigMethod(
    private val functionName: String,
    private val returnType: ReturnType,
    private val valueProvider: () -> Any?,
    /**
     * Internal name of the returned enum. Required for [ReturnType.Enum] and unused otherwise.
     */
    private val enumInternalName: String? = null,
) {

    private val descriptor: String = when (returnType) {
        ReturnType.Enum -> "()L${checkNotNull(enumInternalName)};"
        else -> returnType.descriptor
    }

    fun isConfigInstrumentationTarget(name: String, descriptor: String): Boolean {
        return functionName == name && descriptor == this.descriptor
    }

    @Suppress("UNCHECKED_CAST")
    fun getMethodVisitor(api: Int, visitor: MethodVisitor): MethodVisitor {
        val result = valueProvider() ?: return visitor
        return when (returnType) {
            ReturnType.Boolean -> BooleanReturnValueMethodVisitor(
                result as Boolean,
                api,
                visitor,
            )
            ReturnType.Int -> IntReturnValueMethodVisitor(
                result as Int,
                api,
                visitor,
            )
            ReturnType.Long -> LongReturnValueMethodVisitor(
                result as Long,
                api,
                visitor,
            )
            ReturnType.String -> StringReturnValueMethodVisitor(
                result as String,
                api,
                visitor,
            )
            ReturnType.StringList -> StringListReturnValueMethodVisitor(
                result as List<String>,
                api,
                visitor,
            )
            ReturnType.Map -> MapReturnValueMethodVisitor(
                result as Map<String, String>,
                api,
                visitor,
            )
            ReturnType.Enum -> EnumReturnValueMethodVisitor(
                checkNotNull(enumInternalName),
                result as String,
                api,
                visitor,
            )
        }
    }
}
