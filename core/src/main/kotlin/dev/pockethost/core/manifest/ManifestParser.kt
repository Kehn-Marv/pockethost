package dev.pockethost.core.manifest

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration

/**
 * Parses and validates `pockethost.yaml`.
 *
 * Parsing (YAML -> [Manifest]) and validation (rules) are reported together so the caller sees a
 * single, friendly result. Unknown keys are rejected to catch typos early.
 */
object ManifestParser {

    private val yaml = Yaml(
        configuration = YamlConfiguration(
            strictMode = true, // reject unknown properties
        ),
    )

    sealed interface Result {
        data class Ok(val manifest: Manifest, val warnings: List<String>) : Result
        data class Error(val errors: List<String>, val warnings: List<String> = emptyList()) : Result
    }

    fun parse(source: String): Result {
        if (source.isBlank()) return Result.Error(listOf("manifest is empty"))

        val manifest = try {
            yaml.decodeFromString(Manifest.serializer(), source)
        } catch (e: Exception) {
            return Result.Error(listOf("could not parse manifest: ${e.message?.lineSequence()?.firstOrNull() ?: e::class.simpleName}"))
        }

        val validation = ManifestValidator.validate(manifest)
        return if (validation.isValid) {
            Result.Ok(manifest, validation.warnings)
        } else {
            Result.Error(validation.errors, validation.warnings)
        }
    }

    /** Serialises a manifest back to YAML (used for snapshots and export). */
    fun encode(manifest: Manifest): String = yaml.encodeToString(Manifest.serializer(), manifest)
}
