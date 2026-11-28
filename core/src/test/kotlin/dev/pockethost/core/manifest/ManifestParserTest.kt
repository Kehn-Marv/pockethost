package dev.pockethost.core.manifest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManifestParserTest {

    @Test
    fun `parses a complete valid manifest`() {
        val yaml = """
            name: telegram-echo
            runtime: python
            runtimeVersion: "3.14"
            entrypoint: main.py
            env:
              LOG_LEVEL: info
            secrets:
              - TELEGRAM_BOT_TOKEN
            dependencies:
              packages:
                - requests
            ports:
              - name: http
                port: 8080
            volumes:
              - name: data
                path: ./data
            health:
              type: http
              path: /healthz
              port: http
              intervalSeconds: 30
              timeoutSeconds: 5
            resources:
              memoryMb: 256
              profile: balanced
            restart:
              policy: on-failure
              maxRetries: 10
        """.trimIndent()

        val result = ManifestParser.parse(yaml)
        assertTrue("expected Ok but was $result", result is ManifestParser.Result.Ok)
        val ok = result as ManifestParser.Result.Ok
        assertEquals("telegram-echo", ok.manifest.name)
        assertEquals(HealthType.HTTP, ok.manifest.health.type)
        assertEquals(ResourceProfile.BALANCED, ok.manifest.resources.profile)
        assertEquals(RestartPolicyKind.ON_FAILURE, ok.manifest.restart.policy)
        assertEquals(listOf("TELEGRAM_BOT_TOKEN"), ok.manifest.secrets)
    }

    @Test
    fun `minimal manifest with only name and entrypoint is valid`() {
        val result = ManifestParser.parse("name: tiny\nentrypoint: app.py\n")
        assertTrue(result is ManifestParser.Result.Ok)
    }

    @Test
    fun `missing entrypoint and start is an error`() {
        val result = ManifestParser.parse("name: tiny\n")
        assertTrue(result is ManifestParser.Result.Error)
        val err = result as ManifestParser.Result.Error
        assertTrue(err.errors.any { it.contains("entrypoint") })
    }

    @Test
    fun `invalid name is reported`() {
        val result = ManifestParser.parse("name: Bad_Name!\nentrypoint: a.py\n")
        assertTrue(result is ManifestParser.Result.Error)
    }

    @Test
    fun `unknown key is rejected`() {
        val result = ManifestParser.parse("name: x\nentrypoint: a.py\nbogusKey: 1\n")
        assertTrue(result is ManifestParser.Result.Error)
    }

    @Test
    fun `health check referencing undefined port fails`() {
        val yaml = """
            name: x
            entrypoint: a.py
            health:
              type: tcp
              port: nope
        """.trimIndent()
        val result = ManifestParser.parse(yaml)
        assertTrue(result is ManifestParser.Result.Error)
        assertTrue((result as ManifestParser.Result.Error).errors.any { it.contains("undefined port") })
    }

    @Test
    fun `secret and env collision fails`() {
        val yaml = """
            name: x
            entrypoint: a.py
            env:
              TOKEN: abc
            secrets:
              - TOKEN
        """.trimIndent()
        val result = ManifestParser.parse(yaml)
        assertTrue(result is ManifestParser.Result.Error)
    }

    @Test
    fun `privileged port produces a warning but not an error`() {
        val yaml = """
            name: x
            entrypoint: a.py
            ports:
              - name: http
                port: 80
        """.trimIndent()
        val result = ManifestParser.parse(yaml)
        assertTrue(result is ManifestParser.Result.Ok)
        assertTrue((result as ManifestParser.Result.Ok).warnings.any { it.contains("privileged") })
    }

    @Test
    fun `absolute volume path is rejected`() {
        val yaml = """
            name: x
            entrypoint: a.py
            volumes:
              - name: data
                path: /etc/data
        """.trimIndent()
        assertTrue(ManifestParser.parse(yaml) is ManifestParser.Result.Error)
    }

    private fun errorsOf(yaml: String): List<String> {
        val result = ManifestParser.parse(yaml.trimIndent())
        assertTrue("expected Error but was $result", result is ManifestParser.Result.Error)
        return (result as ManifestParser.Result.Error).errors
    }

    @Test
    fun `volume path that names the project root is rejected`() {
        for (path in listOf(".", "./", "\"\"")) {
            val errors = errorsOf(
                """
                name: x
                entrypoint: a.py
                volumes:
                  - name: data
                    path: $path
                """,
            )
            assertTrue("path '$path': $errors", errors.any { it.contains("not the project root") })
        }
    }

    @Test
    fun `two volumes on the same path are rejected`() {
        val errors = errorsOf(
            """
            name: x
            entrypoint: a.py
            volumes:
              - name: one
                path: data
              - name: two
                path: ./data/
            """,
        )
        assertTrue(errors.toString(), errors.any { it.contains("more than one volume") })
    }

    @Test
    fun `requirements outside the project is rejected`() {
        val errors = errorsOf(
            """
            name: x
            entrypoint: a.py
            dependencies:
              requirements: ../other/requirements.txt
            """,
        )
        assertTrue(errors.toString(), errors.any { it.contains("dependencies.requirements") })
    }

    @Test
    fun `health timings must be positive`() {
        val errors = errorsOf(
            """
            name: x
            entrypoint: a.py
            ports:
              - name: http
                port: 8080
            health:
              type: http
              port: http
              intervalSeconds: 0
              timeoutSeconds: -1
              gracePeriodSeconds: -5
            """,
        )
        assertTrue(errors.toString(), errors.any { it.contains("intervalSeconds must be at least 1") })
        assertTrue(errors.toString(), errors.any { it.contains("timeoutSeconds must be at least 1") })
        assertTrue(errors.toString(), errors.any { it.contains("gracePeriodSeconds cannot be negative") })
    }

    @Test
    fun `duplicate port numbers are rejected`() {
        val errors = errorsOf(
            """
            name: x
            entrypoint: a.py
            ports:
              - name: http
                port: 8080
              - name: admin
                port: 8080
            """,
        )
        assertTrue(errors.toString(), errors.any { it.contains("declared more than once") })
    }

    @Test
    fun `entrypoint must be a script or a module`() {
        assertTrue(errorsOf("name: x\nentrypoint: app:main\n").any { it.contains("use 'start'") })
        assertTrue(ManifestParser.parse("name: x\nentrypoint: app.main\n") is ManifestParser.Result.Ok)
    }

    @Test
    fun `unshipped runtime version and per-project profile only warn`() {
        val result = ManifestParser.parse("name: x\nentrypoint: a.py\nruntimeVersion: \"3.12\"\nresources:\n  profile: performance\n")
        assertTrue("expected Ok but was $result", result is ManifestParser.Result.Ok)
        val warnings = (result as ManifestParser.Result.Ok).warnings
        assertTrue(warnings.toString(), warnings.any { it.contains("runtimeVersion") })
        assertTrue(warnings.toString(), warnings.any { it.contains("resources.profile") })
    }

    @Test
    fun `migrate command is parsed and shell syntax only warns`() {
        val ok = ManifestParser.parse("name: x\nentrypoint: a.py\nmigrate: python manage.py migrate\n")
        assertTrue("expected Ok but was $ok", ok is ManifestParser.Result.Ok)
        assertEquals("python manage.py migrate", (ok as ManifestParser.Result.Ok).manifest.migrate)
        assertTrue(ok.warnings.isEmpty())

        val shell = ManifestParser.parse("name: x\nentrypoint: a.py\nmigrate: \"python a.py && python b.py\"\n")
        assertTrue(shell is ManifestParser.Result.Ok)
        assertTrue((shell as ManifestParser.Result.Ok).warnings.any { it.contains("not run through a shell") })

        assertTrue(errorsOf("name: x\nentrypoint: a.py\nmigrate: \"  \"\n").any { it.contains("migrate must be a command") })
    }

    @Test
    fun `round trips through encode and parse`() {
        val original = Manifest(name = "round-trip", entrypoint = "main.py", secrets = listOf("API_KEY"))
        val encoded = ManifestParser.encode(original)
        val reparsed = ManifestParser.parse(encoded)
        assertTrue("re-parse failed: $reparsed", reparsed is ManifestParser.Result.Ok)
        assertEquals(original.name, (reparsed as ManifestParser.Result.Ok).manifest.name)
        assertEquals(original.secrets, reparsed.manifest.secrets)
    }
}
