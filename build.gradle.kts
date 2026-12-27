// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
  alias(libs.plugins.android.application) apply false
  alias(libs.plugins.kotlin.compose) apply false
  alias(libs.plugins.google.devtools.ksp) apply false
  alias(libs.plugins.secrets) apply false
  alias(libs.plugins.google.services) apply false
}

// Automatically restores debug.keystore from debug.keystore.base64 (or generates a valid debug
// keystore via keytool) whenever debug.keystore is absent (e.g., on GitHub Actions or fresh exports).
// Leaves existing debug.keystore and signingConfigs untouched.
abstract class EnsureDebugKeystoreTask : org.gradle.api.DefaultTask() {
  @get:org.gradle.api.tasks.Internal
  abstract val keystorePath: org.gradle.api.provider.Property<String>

  @get:org.gradle.api.tasks.Internal
  abstract val keystoreBase64Path: org.gradle.api.provider.Property<String>

  @org.gradle.api.tasks.TaskAction
  fun ensureKeystore() {
    val keystoreFile = java.io.File(keystorePath.get())
    if (keystoreFile.exists() && keystoreFile.length() > 0L) {
      return
    }

    val b64File = java.io.File(keystoreBase64Path.get())
    if (b64File.exists() && b64File.length() > 0L) {
      val cleaned = b64File.readText(Charsets.UTF_8).replace(Regex("\\s+"), "")
      runCatching {
        val decoded = java.util.Base64.getDecoder().decode(cleaned)
        if (decoded.isNotEmpty()) {
          keystoreFile.parentFile?.mkdirs()
          keystoreFile.writeBytes(decoded)
          logger.lifecycle("Restored debug.keystore from debug.keystore.base64")
        }
      }.onFailure {
        if (keystoreFile.exists()) keystoreFile.delete()
      }
    }

    if (!keystoreFile.exists() || keystoreFile.length() == 0L) {
      keystoreFile.parentFile?.mkdirs()
      val javaHomeKeytool = java.io.File(System.getProperty("java.home"), "bin/keytool")
      val keytoolExecutable = if (javaHomeKeytool.exists()) javaHomeKeytool.absolutePath else "keytool"
      val process = ProcessBuilder(
        keytoolExecutable,
        "-genkeypair",
        "-noprompt",
        "-keystore", keystoreFile.absolutePath,
        "-storepass", "android",
        "-alias", "androiddebugkey",
        "-keypass", "android",
        "-keyalg", "RSA",
        "-keysize", "2048",
        "-validity", "10000",
        "-dname", "CN=Android Debug,O=Android,C=US"
      ).redirectErrorStream(true).start()
      val output = process.inputStream.bufferedReader().readText()
      val exitCode = process.waitFor()
      if (exitCode != 0) {
        throw org.gradle.api.GradleException(
          "Failed to generate debug.keystore (exit code $exitCode): $output"
        )
      }
      logger.lifecycle("Generated debug.keystore with keytool")
    }
  }
}

val ensureDebugKeystore = tasks.register<EnsureDebugKeystoreTask>("ensureDebugKeystore") {
  keystorePath.set(layout.projectDirectory.file("debug.keystore").asFile.absolutePath)
  keystoreBase64Path.set(layout.projectDirectory.file("debug.keystore.base64").asFile.absolutePath)
  outputs.upToDateWhen { false }
}

subprojects {
  tasks.matching { it.name == "validateSigningDebug" }.configureEach {
    dependsOn(ensureDebugKeystore)
  }
}

