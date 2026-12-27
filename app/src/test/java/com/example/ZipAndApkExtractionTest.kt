package com.example

import com.example.data.model.ProjectBuildType
import com.example.data.model.TargetOverride
import com.example.data.remote.StreamingBase64Encoder
import com.example.data.remote.StreamingBinarySliceRequestBody
import com.example.domain.ApkStorageHelper
import com.example.domain.ZipMetaEntry
import com.example.domain.ZipProjectInspector
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipAndApkExtractionTest {

    @Test
    fun `extracts apk wrapped inside zip artifact`() {
        val fakeApkPayload = "PK_FAKE_APK_CONTENT_12345".toByteArray()

        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("app-debug.apk"))
                zos.write(fakeApkPayload)
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val extracted = ApkStorageHelper.extractBestArtifactFromZipBytes(
            zipBytes = zipBytes,
            fallbackBase = "TestApp"
        )

        assertNotNull(extracted)
        assertEquals("TestApp-debug.apk", extracted!!.first)
        assertArrayEquals(fakeApkPayload, extracted.second)
    }

    @Test
    fun `extracts windows exe wrapped inside github artifact zip`() {
        val fakeExePayload = "MZ_WINDOWS_EXE_PAYLOAD_999".toByteArray()

        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("dist/DesktopTool.exe"))
                zos.write(fakeExePayload)
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val extracted = ApkStorageHelper.extractBestArtifactFromZipBytes(
            zipBytes = zipBytes,
            fallbackBase = "DesktopTool"
        )

        assertNotNull(extracted)
        assertEquals("DesktopTool.exe", extracted!!.first)
        assertEquals("EXE", ApkStorageHelper.detectArtifactType(extracted.first))
        assertArrayEquals(fakeExePayload, extracted.second)
    }

    @Test
    fun `extracts single arbitrary build output file from zip`() {
        val fakeJarPayload = "JAVA_JAR_BYTES".toByteArray()

        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("output/my-service.jar"))
                zos.write(fakeJarPayload)
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val extracted = ApkStorageHelper.extractBestArtifactFromZipBytes(
            zipBytes = zipBytes,
            fallbackBase = "Service"
        )

        assertNotNull(extracted)
        assertEquals("my-service.jar", extracted!!.first)
        assertEquals("JAR", ApkStorageHelper.detectArtifactType(extracted.first))
        assertArrayEquals(fakeJarPayload, extracted.second)
    }

    @Test
    fun `extracts apk from nested zip archive`() {
        val fakeApkPayload = "NESTED_APK_BYTES".toByteArray()

        val innerZip = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("release/my-app.apk"))
                zos.write(fakeApkPayload)
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val outerZip = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("artifact.zip"))
                zos.write(innerZip)
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val extracted = ApkStorageHelper.extractBestArtifactFromZipBytes(
            zipBytes = outerZip,
            fallbackBase = "NestedApp"
        )

        assertNotNull(extracted)
        assertEquals("my-app.apk", extracted!!.first)
        assertArrayEquals(fakeApkPayload, extracted.second)
    }

    @Test
    fun `detects python project and generates windows exe workflow`() {
        val entries = listOf(
            ZipMetaEntry("main.py", 32L, "import tkinter as tk\nprint('hi')"),
            ZipMetaEntry("requirements.txt", 16L, "requests==2.31.0")
        )

        val buildType = ZipProjectInspector.detectProjectBuildType(entries, TargetOverride.AUTO)
        assertEquals(ProjectBuildType.PYTHON_WINDOWS, buildType)
        assertEquals("windows-python-exe.yml", buildType.workflowFileName)

        val yaml = ZipProjectInspector.generateWorkflowYaml(
            buildType = buildType,
            metaEntries = entries,
            appName = "MyTool",
            gradleVersion = "8.7",
            preferWrapper = false
        )
        assertTrue(yaml.contains("windows-latest"))
        assertTrue(yaml.contains("pyinstaller"))
        assertTrue(yaml.contains("dist/*.exe"))
    }

    @Test
    fun `detects android gradle project and generates android apk workflow`() {
        val entries = listOf(
            ZipMetaEntry("settings.gradle.kts", 32L, """rootProject.name = "DemoApp""""),
            ZipMetaEntry("app/build.gradle.kts", 64L, """android { defaultConfig { applicationId = "com.demo.app" } }""")
        )

        val buildType = ZipProjectInspector.detectProjectBuildType(entries, TargetOverride.AUTO)
        assertEquals(ProjectBuildType.ANDROID_APK, buildType)
        assertEquals("android-apk.yml", buildType.workflowFileName)

        val yaml = ZipProjectInspector.generateWorkflowYaml(
            buildType = buildType,
            metaEntries = entries,
            appName = "DemoApp",
            gradleVersion = "8.7",
            preferWrapper = true
        )
        assertTrue(yaml.contains("ubuntu-latest"))
        assertTrue(yaml.contains("apk"))
        assertTrue(yaml.contains("debug.keystore.base64"))
        assertTrue(yaml.contains("keytool -list"))
        assertTrue(yaml.contains("keytool -genkeypair"))
        assertTrue(yaml.contains("sed -i 's/\\r$//' ./gradlew"))
        assertTrue(yaml.contains("permissions:"))
        assertTrue(yaml.contains("-Djava.awt.headless=true"))
    }

    @Test
    fun `detects dotnet project and generates windows exe workflow`() {
        val entries = listOf(
            ZipMetaEntry("WinApp.csproj", 48L, "<Project Sdk=\"Microsoft.NET.Sdk\"></Project>"),
            ZipMetaEntry("Program.cs", 30L, "Console.WriteLine(\"Hi\");")
        )

        val buildType = ZipProjectInspector.detectProjectBuildType(entries, TargetOverride.AUTO)
        assertEquals(ProjectBuildType.DOTNET_WINDOWS, buildType)
        assertEquals("windows-dotnet-exe.yml", buildType.workflowFileName)

        val yaml = ZipProjectInspector.generateWorkflowYaml(
            buildType = buildType,
            metaEntries = entries,
            appName = "WinApp",
            gradleVersion = "8.7",
            preferWrapper = false
        )
        assertTrue(yaml.contains("windows-latest"))
        assertTrue(yaml.contains("dotnet"))
    }

    @Test
    fun `streaming base64 encoder matches jdk encoder across mod3 lengths and buffer boundary`() {
        val testSizes = listOf(0, 1, 2, 3, 4, 5, 12287, 12288, 12289, 25000)
        for (len in testSizes) {
            val raw = ByteArray(len) { idx -> ((idx * 37 + 13) and 0xFF).toByte() }
            val expectedB64 = Base64.getEncoder().encodeToString(raw)
            val expectedJson = """{"encoding":"base64","content":"$expectedB64"}"""

            val buffer = Buffer()
            var reportedBytes = 0L
            StreamingBase64Encoder.writeBlobJson(
                input = ByteArrayInputStream(raw),
                sink = buffer,
                onRawBytesRead = { delta -> reportedBytes += delta }
            )
            val actualJson = buffer.readUtf8()

            assertEquals("Raw bytes read mismatch for length $len", len.toLong(), reportedBytes)
            assertEquals(
                "Exact content length mismatch for length $len",
                StreamingBase64Encoder.exactBlobJsonLength(len.toLong()),
                actualJson.toByteArray(Charsets.UTF_8).size.toLong()
            )
            assertEquals("JSON output mismatch for length $len", expectedJson, actualJson)
        }
    }

    @Test
    fun `streaming binary slice request body extracts exact offset slice`() {
        val source = ByteArray(200_000) { idx -> (idx % 251).toByte() }
        val offset = 70_000L
        val sliceLen = 85_432L

        val progressEvents = mutableListOf<Long>()
        val body = StreamingBinarySliceRequestBody(
            offsetBytes = offset,
            sliceLengthBytes = sliceLen,
            openStream = { ByteArrayInputStream(source) },
            onProgressBytes = { progressEvents.add(it) }
        )

        val sink = Buffer()
        body.writeTo(sink)
        val actual = sink.readByteArray()
        val expected = source.copyOfRange(offset.toInt(), (offset + sliceLen).toInt())

        assertEquals(sliceLen, body.contentLength())
        assertArrayEquals(expected, actual)
        assertEquals(sliceLen, progressEvents.lastOrNull())
    }
}
