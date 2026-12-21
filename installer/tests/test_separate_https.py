"""Verify the frozen public origin all the way through Compose and readiness."""
import pathlib
import tempfile
import unittest
from unittest.mock import Mock, patch

import test_compact_runtime
from test_runner import r


class SeparateHttpsTests(unittest.TestCase):
    domain = "meet.example.com"
    origin = "https://meet.example.com:8443"
    admin_origin = "https://meet.example.com:9443"

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = pathlib.Path(directory.name)
        self.fixture = test_compact_runtime.CompactRuntimeTests()
        self.worker = self.fixture.worker(self.root, "compact-test")
        self.worker.options.update(allowSharedNginx=True, allowAlternateHttps=True)
        self.worker.options["admin"] = {"username": "operator", "httpsPort": 9443}
        self.worker.plan.update(
            ingress={"mode": "separate", "httpMode": "direct", "httpsPort": 8443, "owner443": "caddy"},
            options=self.worker.options,
            releaseSha256=r.digest(r.canonical(self.worker.manifest)),
        )
        (self.worker.release / "dockers/production/admin.conf.template").write_text(
            "server { listen 8081 ssl; ssl_certificate @@ADMIN_TLS_CERT@@; ssl_certificate_key @@ADMIN_TLS_KEY@@; }"
        )

    def configure(self, mode):
        self.worker.plan["ingress"]["httpMode"] = mode
        document, values = self.fixture.configure(self.root, self.worker)
        services = document["services"]
        expected = ["8443:443", "9443:8081"]
        if mode == "direct":
            expected.append("80:80")
        self.assertCountEqual(expected, services["proxy"]["ports"])
        self.assertNotIn("ports", services["api"])
        self.assertEqual(8443, self.worker.https_port)
        self.assertEqual(self.origin, self.worker.public_origin)
        for key in ("PUBLIC_FRONTEND_URL", "MINIO_PUBLIC_ENDPOINT", "WS_ALLOWED_ORIGINS"):
            self.assertEqual(self.origin, values[key])
        for key in ("PUBLIC_FRONTEND_URL", "MINIO_PUBLIC_ENDPOINT"):
            self.assertEqual(self.origin, services["frontend"]["environment"][key])
        self.assertEqual(self.admin_origin, values["ADMIN_PUBLIC_URL"])
        self.assertEqual(self.domain, values["TURN_REALM"])
        self.assertIn("turns:meet.example.com:5349", values["TURN_URLS"])
        with patch.object(r, "no_symlink"):
            self.worker.write_nginx(tls=True)
        proxy = self.worker.config / "proxy"
        self.assertIn("listen 8081 ssl", (proxy / "meetspace-admin.conf").read_text())
        config = (proxy / "default.conf").read_text()
        self.assertIn("listen 443 ssl", config)
        self.assertIn("server_name meet.example.com;", config)
        return config

    def test_direct_redirect_keeps_port_and_request_uri(self):
        config = self.configure("direct")
        self.assertIn("listen 80;", config)
        self.assertIn("/.well-known/acme-challenge/", config)
        self.assertIn("return 308 " + self.origin + "$request_uri;", config)

    def test_host_nginx_only_handles_http_and_acme(self):
        self.configure("nginx")
        before = self.worker.host_nginx_config(False).decode()
        after = self.worker.host_nginx_config(True).decode()
        for config in (before, after):
            self.assertIn("listen 80;", config)
            self.assertIn("/.well-known/acme-challenge/", config)
            self.assertNotIn("listen 443", config)
            self.assertNotIn("ssl_certificate", config)
            self.assertNotIn("proxy_pass", config)
        self.assertIn("return 308 " + self.origin + "$request_uri;", after)

    def test_external_http_no_bindings_on_either_standard_host_port(self):
        self.configure("external")

    def test_external_http_wrong_challenge_stops_before_docker_and_removes_probe(self):
        self.worker.plan["ingress"]["httpMode"] = "external"
        webroot = self.root / "challenge" / self.domain
        with patch.object(r, "ROOT", self.root), patch.object(r, "no_symlink"), \
                patch.object(r.Worker, "challenge_directory", webroot), \
                patch.object(r, "PHASES", ("docker",)), patch.object(r, "disk_free", return_value=20 * 1024**3), \
                patch.object(r.http.client, "HTTPConnection") as http, patch.object(r.time, "sleep"), \
                patch.object(self.worker, "phase_docker") as docker:
            response = http.return_value.getresponse.return_value
            response.status = 200
            response.read.return_value = b"unrelated site"
            r.state_write(self.worker.directory, "running", "queued")
            self.worker.execute()
            state = r.read_json(self.worker.directory / "state.json")
        self.assertEqual("EXTERNAL_ACME_ROUTE", state["errorCode"])
        self.assertEqual("needs_recovery", state["state"])
        docker.assert_not_called()
        self.assertEqual(80, http.call_args.kwargs["port"])
        self.assertEqual(self.domain, http.return_value.request.call_args.kwargs["headers"]["Host"])
        self.assertFalse(any((webroot / ".well-known/acme-challenge").iterdir()))

    def test_external_http_alone_preserves_free_standard_https(self):
        self.worker.plan["ingress"].update(httpMode="external", httpsPort=443, owner443="")
        document, values = self.fixture.configure(self.root, self.worker)
        self.assertCountEqual(["443:443", "9443:8081"], document["services"]["proxy"]["ports"])
        self.assertEqual("https://" + self.domain, values["PUBLIC_FRONTEND_URL"])

    def test_existing_default_and_shared_plans_still_use_standard_https(self):
        del self.worker.plan["ingress"]
        self.assertEqual(443, self.worker.https_port)
        self.assertEqual("https://" + self.domain, self.worker.public_origin)
        document, _ = self.fixture.configure(self.root, self.worker)
        self.assertCountEqual(["80:80", "443:443", "9443:8081"], document["services"]["proxy"]["ports"])
        self.worker.plan["ingress"] = {"mode": "nginx", "loopbackPort": 19080}
        self.assertEqual(443, self.worker.https_port)
        self.assertEqual("https://" + self.domain, self.worker.public_origin)
        self.assertIn(b"listen 443 ssl;", self.worker.host_nginx_config(True))

    def test_resume_rejects_environment_reverting_to_other_service(self):
        self.configure("direct")
        env = self.worker.env_file
        env.write_text(env.read_text().replace(self.origin, "https://" + self.domain))
        with self.assertRaises(r.InstallError) as failure:
            self.fixture.configure(self.root, self.worker)
        self.assertEqual("CONFIG_CHANGED", failure.exception.code)

    def test_version_ws_and_admin_checks_never_probe_foreign_https(self):
        self.configure("direct")
        images = r.strict_json(self.worker.images_file.read_bytes())

        def inspect(args, **kwargs):
            service = args[-1]
            bindings = {}
            if service == "proxy":
                bindings = {port + "/tcp": [{"HostIp": "", "HostPort": host}]
                            for port, host in (("80", "80"), ("443", "8443"), ("8081", "9443"))}
            return r.canonical({"Image": images[service], "State": {"Running": True},
                                "HostConfig": {"PortBindings": bindings}})

        with patch.object(r, "no_symlink"), patch.object(r, "run", side_effect=inspect), \
                patch.object(self.worker, "wait_healthy"), patch.object(r, "turn_readiness"), \
                patch.object(self.worker, "compose", side_effect=lambda *a, **kw: a[-1].encode()), \
                patch.object(r.urllib.request, "build_opener") as opener, \
                patch.object(r.http.client, "HTTPSConnection") as https, \
                patch.object(r.socket, "create_connection") as tcp, \
                patch.object(r.ssl, "create_default_context") as context:
            version = {k: self.worker.manifest[k] for k in ("commit", "version")}
            opener.return_value.open.return_value.__enter__.return_value.read.return_value = r.canonical(version)
            connection = https.return_value
            connection.getresponse.side_effect = [Mock(status=n) for n in (401, 200, 401, 404)]
            self.worker.phase_readiness()

        self.assertEqual([self.origin + "/version", self.origin + "/version.json"],
                         [c.args[0].full_url for c in opener.return_value.open.call_args_list])
        self.assertEqual([8443, 9443, 9443, 8443],
                         [c.args[1] if len(c.args) > 1 else c.kwargs.get("port") for c in https.call_args_list])
        websocket = connection.request.call_args_list[0]
        self.assertEqual(("GET", "/api/v1/ws"), websocket.args)
        self.assertEqual(self.origin, websocket.kwargs["headers"]["Origin"])
        self.assertEqual([(self.domain, 5349), ("127.0.0.1", 9443), ("127.0.0.1", 9443), ("127.0.0.1", 8443)],
                         [c.args[0] for c in tcp.call_args_list])
        for call in context.return_value.wrap_socket.call_args_list:
            self.assertEqual(self.domain, call.kwargs["server_hostname"])
        evidence = r.strict_json((self.worker.directory / "evidence.json").read_bytes())
        self.assertEqual(self.admin_origin, evidence["adminUrl"])
        self.assertEqual("operator", evidence["adminUsername"])
        self.assertIn("public-admin-denied", evidence["checks"])
