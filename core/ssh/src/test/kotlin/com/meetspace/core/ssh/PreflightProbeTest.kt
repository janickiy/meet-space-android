package com.meetspace.core.ssh

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class PreflightProbeTest {
    @Test fun resolvesContainerInsteadOfDockerProxyAndSeparatesHostNginx() {
        val fields = probe(
            """
            LISTEN 0 128 [::]:443 [::]:* users:(("docker-proxy",pid=100,fd=8))
            LISTEN 0 128 *:80 *:* users:(("nginx",pid=42,fd=7),("nginx",pid=62,fd=7))
            """.trimIndent(),
            "edge-1 0.0.0.0:443->8443/tcp, [::]:443->8443/tcp, 0.0.0.0:9090->80/tcp, 80/udp",
        )
        assertEquals("nginx", fields["tcp_80_owner"])
        assertEquals("docker:edge-1", fields["tcp_443_owner"])
        assertEquals("yes", fields["nginx_http"])
        assertEquals("no", fields["nginx_shared"])
    }

    @Test fun dockerNatWithoutListenerMatchesOnlyPublishedHostTcpPorts() {
        val fields = probe("", "edge 443/tcp, 0.0.0.0:441-445->8441-8445/tcp, [::]:80->80/udp, 0.0.0.0:8080->80/tcp")
        assertEquals("free", fields["tcp_80"])
        assertEquals("busy", fields["tcp_443"])
        assertEquals("docker:edge", fields["tcp_443_owner"])
    }

    @Test fun nginxMustOwnEveryListenerAndInvalidProcessNamesNeverReachTheProtocol() {
        val nginx = """LISTEN 0 128 [::]:443 [::]:* users:(("nginx",pid=10,fd=7))"""
        val mixed = """LISTEN 0 128 *:443 *:* users:(("nginx",pid=2,fd=7),("caddy",pid=8,fd=7))"""
        assertEquals("yes", probe(nginx)["nginx_shared"])
        val fields = probe("$nginx\n$mixed")
        assertEquals("nginx,caddy", fields["tcp_443_owner"])
        assertEquals("no", fields["nginx_shared"])
        val unsafe = probe("""LISTEN 0 128 *:443 *:* users:(("unexpected/arg",pid=2,fd=7))""")
        assertEquals("busy", unsafe["tcp_443"])
        assertEquals("", unsafe["tcp_443_owner"])
    }

    // Exercise the real read-only script. All external discovery commands go through a
    // fake timeout so the test never contacts Docker, systemd, DNS or sudo on the host.
    private fun probe(listeners: String, published: String = ""): Map<String, String> {
        assumeTrue(File("/bin/sh").canExecute())
        val fixture = """
            id() { echo 1000; }
            sudo() { :; }
            ss() { :; }
            docker() { :; }
            timeout() {
              shift
              case "${'$'}*" in
                "sudo -n true"|"systemctl is-active --quiet nginx"|"ss -H -lun") return 0;;
                "sudo -n ss -H -ltnp") printf '%s\n' "${'$'}LISTENERS";;
                "ss -H -ltnp") echo 'LISTEN 0 128 *:443 *:*';;
                "docker --host unix:///var/run/docker.sock ps "*) printf '%s\n' "${'$'}PUBLISHED";;
                *) return 1;;
              esac
            }
        """.trimIndent()
        val process = ProcessBuilder("/bin/sh", "-s", "--", "test.invalid", "127.0.0.1").apply {
            environment()["LISTENERS"] = listeners
            environment()["PUBLISHED"] = published
            environment()["LC_ALL"] = "C"
        }.start()
        try {
            process.outputStream.bufferedWriter().use { it.write(fixture + "\n" + PreflightProbe.script) }
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            assertEquals(process.errorStream.bufferedReader().readText(), 0, process.exitValue())
            val lines = process.inputStream.bufferedReader().readLines()
            return lines.associate {
                val parts = it.split('\t')
                assertEquals(3, parts.size)
                assertEquals("MSPF1", parts[0])
                parts[1] to parts[2]
            }.also { assertEquals(lines.size, it.size) }
        } finally {
            process.destroyForcibly()
        }
    }
}
