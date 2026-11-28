package io.github.cdsap.fatbinary

import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.jvm.tasks.Jar
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testkit.runner.GradleRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Modifier
import java.util.jar.JarFile
import javax.inject.Inject


class FatBinaryPluginTest {

    @Rule
    @JvmField
    val testProjectDir = TemporaryFolder()

    @Test
    fun fatBinaryTaskUsesInjectedObjectFactory() {
        val constructor = FatBinaryTask::class.java.getConstructor(ObjectFactory::class.java)
        assertTrue(constructor.isAnnotationPresent(Inject::class.java))
        assertFalse(Modifier.isAbstract(FatBinaryTask::class.java.modifiers))
        assertFalse(Modifier.isFinal(FatBinaryTask::class.java.modifiers))
        for (getterName in listOf("getFatJar", "getOutputFile")) {
            val getter = FatBinaryTask::class.java.getMethod(getterName)
            assertEquals(RegularFileProperty::class.java, getter.returnType)
        }
        assertTrue(
            FatBinaryTask::class.java.getMethod("getFatJar")
                .isAnnotationPresent(InputFile::class.java)
        )
        assertTrue(
            FatBinaryTask::class.java.getMethod("getOutputFile")
                .isAnnotationPresent(OutputFile::class.java)
        )

        val project = ProjectBuilder.builder().build()
        val task = project.tasks.register("fatBinary", FatBinaryTask::class.java).get()
        val jarFile = project.file("input.jar")
        val binaryFile = project.file("binary")
        task.fatJar.set(jarFile)
        task.outputFile.set(binaryFile)
        assertEquals(jarFile, task.fatJar.get().asFile)
        assertEquals(binaryFile, task.outputFile.get().asFile)
    }

    @Test
    fun fatJarWiresJarLazilyWithoutRealizingIt() {
        val project = ProjectBuilder.builder().build()
        project.pluginManager.apply("java")
        project.pluginManager.apply(FatBinaryPlugin::class.java)
        project.extensions.getByType(FatBinaryExtension::class.java).mainClass = "com.example.Main"

        var jarConfigured = false
        project.tasks.named("jar").configure { jarConfigured = true }

        val fatJar = project.tasks.named("fatJar", Jar::class.java).get()

        assertFalse("jar must stay unrealized while configuring fatJar", jarConfigured)
        assertTrue(
            "fatJar must remain dependent on jar",
            fatJar.taskDependencies.getDependencies(fatJar).any { it.name == "jar" }
        )
    }

    @Test
    fun fatBinaryWiresFatJarLazilyWithoutRealizingIt() {
        val project = ProjectBuilder.builder().build()
        project.pluginManager.apply("java")
        project.pluginManager.apply(FatBinaryPlugin::class.java)
        val extension = project.extensions.getByType(FatBinaryExtension::class.java)
        extension.mainClass = "com.example.Main"
        extension.name = "binary"

        var fatJarConfigured = false
        project.tasks.named("fatJar").configure {
            fatJarConfigured = true
        }

        val fatBinary = project.tasks.named("fatBinary", FatBinaryTask::class.java).get()

        assertFalse(
            "fatJar must stay unrealized while configuring fatBinary",
            fatJarConfigured
        )
        assertTrue(
            "fatBinary must remain dependent on fatJar",
            fatBinary.taskDependencies.getDependencies(fatBinary).any { it.name == "fatJar" }
        )

        val fatJar = project.tasks.named("fatJar", Jar::class.java)
        val resolvedFatJar = fatBinary.fatJar.get().asFile
        assertTrue(
            "resolving fatBinary.fatJar must realize fatJar only when its value is requested",
            fatJarConfigured
        )
        val realizedFatJar = fatJar.get()
        assertEquals(
            "fatBinary.fatJar must track fatJar.archiveFile through a lazy provider",
            realizedFatJar.archiveFile.get().asFile,
            resolvedFatJar
        )
    }

    @Test
    fun registersTasksWhenFatBinaryIsAppliedBeforeJava() {
        val project = ProjectBuilder.builder().build()
        project.pluginManager.apply(FatBinaryPlugin::class.java)

        assertFalse(project.tasks.names.contains("fatJar"))
        assertFalse(project.tasks.names.contains("fatBinary"))

        project.pluginManager.apply("java")

        val extension = project.extensions.getByType(FatBinaryExtension::class.java)
        extension.mainClass = "com.example.Main"
        extension.name = "binary"

        assertTrue(project.tasks.names.contains("fatJar"))
        assertTrue(project.tasks.names.contains("fatBinary"))

        var fatJarConfigured = false
        project.tasks.named("fatJar").configure {
            fatJarConfigured = true
        }
        project.tasks.named("fatBinary", FatBinaryTask::class.java).get()
        assertFalse(
            "fatJar must stay unrealized while configuring fatBinary",
            fatJarConfigured
        )

        assertEquals(
            "com.example.MainKt",
            project.tasks.named("fatJar", Jar::class.java).get().manifest.attributes.get("Main-Class")
        )
        assertEquals(
            project.file("binary"),
            project.tasks.named("fatBinary", FatBinaryTask::class.java).get().outputFile.get().asFile
        )
    }

    @Test
    fun fatJarAndFatBinaryReadFromSingleCapturedExtensionOnApplyTarget() {
        val project = ProjectBuilder.builder().withName("apply-target").build()
        project.pluginManager.apply("java")
        project.pluginManager.apply(FatBinaryPlugin::class.java)

        val extension = project.extensions.getByType(FatBinaryExtension::class.java)
        assertSame(
            "plugin must reuse the FatBinaryExtension instance from target.extensions.create",
            extension,
            project.extensions.getByName("fatBinary")
        )

        extension.mainClass = "com.example.Owned"
        extension.name = "owned-binary"

        val fatJar = project.tasks.named("fatJar", Jar::class.java).get()
        assertEquals(
            "manifest must read mainClass from the captured extension",
            "com.example.OwnedKt",
            fatJar.manifest.attributes.get("Main-Class")
        )

        val fatBinary = project.tasks.named("fatBinary", FatBinaryTask::class.java).get()
        assertEquals(
            "output path must resolve through the apply target project",
            project.file("owned-binary"),
            fatBinary.outputFile.get().asFile
        )

        extension.name = ""
        assertEquals(
            "empty name must keep default output under the apply target build directory",
            project.layout.buildDirectory.file(project.name).get().asFile,
            fatBinary.outputFile.get().asFile
        )
    }

    @Test
    fun fatBinaryResolvesDefaultOutputThroughProjectLayoutAfterExtensionConfigured() {
        val project = ProjectBuilder.builder().withName("layout-demo").build()
        project.pluginManager.apply("java")
        project.pluginManager.apply(FatBinaryPlugin::class.java)

        val extension = project.extensions.getByType(FatBinaryExtension::class.java)
        extension.mainClass = "com.example.Main"

        val fatBinary = project.tasks.named("fatBinary", FatBinaryTask::class.java).get()
        extension.name = "configured-binary"
        assertEquals(project.file("configured-binary"), fatBinary.outputFile.get().asFile)

        extension.name = ""
        val customBuildDir = project.file("custom-build")
        project.layout.buildDirectory.set(customBuildDir)
        assertEquals(
            File(customBuildDir, "layout-demo"),
            fatBinary.outputFile.get().asFile
        )
    }

    @Test
    fun testPluginIsProperlyApplied() {
        writeBuildFile(
            """
                fatBinary {
                    mainClass = "com.example.Main"
                    name = "binary"
                }
            """.trimIndent()
        )
        writeMainSource()

        GradleRunner.create()
            .withProjectDir(testProjectDir.root)
            .withArguments("fatBinary")
            .withPluginClasspath()
            .build()

        assertTrue(File("${testProjectDir.root}/binary").exists())
    }

    @Test
    fun fatJarIncludesContentConfiguredOnJarTask() {
        writeBuildFile(
            """
                fatBinary {
                    mainClass = "com.example.Main"
                }
                tasks.named('jar') {
                    archiveFileName = 'thin.jar'
                    from('extra-content.txt') {
                        into 'custom'
                    }
                }
                tasks.named('fatJar') {
                    archiveFileName = 'fat.jar'
                }
            """.trimIndent()
        )
        testProjectDir.newFile("extra-content.txt").writeText("content configured on jar")

        val result = GradleRunner.create()
            .withProjectDir(testProjectDir.root)
            .withArguments("fatJar")
            .withPluginClasspath()
            .build()

        assertTrue("fatJar must still depend on jar", result.task(":jar") != null)
        JarFile(File(testProjectDir.root, "build/libs/fat.jar")).use { jar ->
            val entry = jar.getJarEntry("custom/extra-content.txt")
                ?: error("Expected content configured on jar in fatJar")
            assertEquals(
                "content configured on jar",
                jar.getInputStream(entry).bufferedReader().use { it.readText() }
            )
        }
    }

    @Test
    fun fatJarWritesConfiguredMainClassToManifest() {
        writeBuildFile(
            """
                fatBinary {
                    mainClass = "com.example.Main"
                    name = "binary"
                }
            """.trimIndent()
        )
        writeMainSource()

        GradleRunner.create()
            .withProjectDir(testProjectDir.root)
            .withArguments("fatJar")
            .withPluginClasspath()
            .build()

        val jarFile = File(testProjectDir.root, "build/libs")
            .listFiles()
            ?.single { it.extension == "jar" }
            ?: error("Expected fatJar output in build/libs")

        JarFile(jarFile).use { jar ->
            assertEquals(
                "com.example.MainKt",
                jar.manifest.mainAttributes.getValue("Main-Class")
            )
        }
    }

    @Test
    fun fatBinaryDefaultsToBuildDirProjectNameWhenNameIsEmpty() {
        writeBuildFile(
            """
                fatBinary {
                    mainClass = "com.example.Main"
                }
            """.trimIndent()
        )
        writeMainSource()

        GradleRunner.create()
            .withProjectDir(testProjectDir.root)
            .withArguments("fatBinary")
            .withPluginClasspath()
            .build()

        val defaultOutput = File(testProjectDir.root, "build/${testProjectDir.root.name}")
        assertTrue(defaultOutput.exists())
    }

    private fun writeBuildFile(fatBinaryBlock: String) {
        testProjectDir.newFile("build.gradle").appendText(
            """
                plugins {
                    id 'io.github.cdsap.fatbinary'
                    id 'java'
                }
                repositories {
                    mavenCentral()
                }

                $fatBinaryBlock

            """.trimIndent()
        )
    }

    private fun writeMainSource() {
        testProjectDir.newFolder("src", "main", "kotlin", "com", "example")
        testProjectDir.newFile("src/main/kotlin/com/example/Main.kt").appendText(
            """
                package com.example
                fun main() {
                   println("hello")
                }
            """.trimIndent()
        )
    }
}
