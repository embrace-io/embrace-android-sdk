package io.embrace.gradle.plugin.instrumentation

import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.LimitExceededException
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.zip.ZipFile

// Regression test that asserts ASM doesn't fail the build due to exceeding
// stack frame limits.
// See: https://github.com/embrace-io/embrace-android-sdk/issues/5141
class SdkFrameComputationTest {

    @Test
    fun `every SDK method recomputes its frames within ASM's compute limits`() {
        val classes = sdkClasses()
        assertTrue("SDK classes not found on the test classpath", classes.containsKey(FACTORY_CLASS))

        val failures = classes.mapNotNull { (name, bytes) ->
            recomputeFrames(bytes)?.let { "${name.removeSuffix(".class")}.$it" }
        }
        assertTrue("Recomputing stack frames exceeded ASM's limits in: $failures", failures.isEmpty())
    }

    private fun recomputeFrames(bytes: ByteArray): String? {
        val writer = object : ClassWriter(COMPUTE_FRAMES) {
            override fun getCommonSuperClass(type1: String, type2: String) = "java/lang/Object"
        }
        writer.setComputeLimits(MAX_BYTES, MAX_OPERATIONS)
        var method: String? = null
        val visitor = object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor? {
                method = name
                return super.visitMethod(access, name, descriptor, signature, exceptions)
            }
        }
        return try {
            ClassReader(bytes).accept(visitor, 0)
            null
        } catch (e: LimitExceededException) {
            "$method (${e.message})"
        }
    }

    private fun sdkClasses(): Map<String, ByteArray> {
        val classes = mutableMapOf<String, ByteArray>()
        checkNotNull(System.getProperty("java.class.path")).split(File.pathSeparator).map(::File).forEach { entry ->
            when {
                entry.isDirectory -> entry.walkTopDown().filter { it.isFile }.forEach { file ->
                    val path = file.relativeTo(entry).invariantSeparatorsPath
                    if (isSdkClass(path)) {
                        classes[path] = file.readBytes()
                    }
                }

                entry.extension == "jar" -> ZipFile(entry).use { zip ->
                    zip.entries().asSequence().filter { isSdkClass(it.name) }.forEach {
                        classes[it.name] = zip.getInputStream(it).use { input -> input.readBytes() }
                    }
                }
            }
        }
        return classes
    }

    private fun isSdkClass(path: String) = path.endsWith(".class") && SDK_PACKAGES.any(path::startsWith)

    private companion object {
        val SDK_PACKAGES = listOf("io/embrace/android/embracesdk/", "io/opentelemetry/kotlin/")

        const val FACTORY_CLASS = "io/embrace/android/embracesdk/internal/instance/RealSdkInstanceFactoryKt.class"

        // A tenth of ASM's default limits of 10MB and 100M operations per method:
        // https://asm.ow2.io/javadoc/org/objectweb/asm/ClassWriter.html#setComputeLimits(int,long)
        const val MAX_BYTES = 10 * 1024 * 1024 / 10
        const val MAX_OPERATIONS = 100_000_000L / 10
    }
}
