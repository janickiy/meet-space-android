"""Plan/apply must agree on coexistence with listeners the installer does not own."""
import contextlib
import copy
import json
import pathlib
import time
import unittest
import uuid
from unittest.mock import patch

from test_runner import ROOT, r


OPTIONS = {"domain": "meet.example.org", "publicIpv4": "8.8.8.8", "allowSharedNginx": True,
           "allowAlternateHttps": True, "admin": {"username": "admin", "httpsPort": 8081}}


def listener(port, name=""):
    process = f' users:(("{name}",pid=412,fd=8))' if name else ""
    return f"LISTEN 0 128 [::]:{port} [::]:*{process}\n".encode()


class IngressSelectionTests(unittest.TestCase):
    def setUp(self):
        self.recipe = json.loads((ROOT / "installer/v1/release.json").read_bytes())

    def rejected(self, code, function, *args):
        with self.assertRaises(r.InstallError) as error:
            function(*args)
        self.assertEqual(code, error.exception.code)

    @contextlib.contextmanager
    def host(self, tcp=b"", published=b"", udp=b""):
        def command(args, **kwargs):
            if args == ["ss", "-H", "-ltnp"]:
                return tcp
            if args == ["ss", "-H", "-lnu"]:
                return udp
            if args == ["docker", "ps", "--format", "{{.Names}} {{.Ports}}"]:
                return published
            if args == ["systemctl", "is-active", "--quiet", "nginx"]:
                return b""
            raise AssertionError(args)
        facts = dict(os="ubuntu", osVersion="24.04", arch="arm64", cpus=2, memoryKiB=4 * 1024**2)
        with patch.object(r, "run", side_effect=command), patch.object(r.shutil, "which", return_value="/usr/bin/test"), \
                patch.object(r, "platform_facts", return_value=facts), patch.object(r, "disk_free", return_value=22 * 1024**3), \
                patch.object(r, "docker_facts", return_value={"installed": False}), patch.object(r, "managed_marker", return_value=None), \
                patch.object(r, "dns_check", return_value=[OPTIONS["publicIpv4"]]), patch.object(r, "check_nginx_domain"), \
                patch.object(pathlib.Path, "exists", lambda path: str(path) == "/var/run/docker.sock"):
            yield

    def test_free_unchanged_shared_nginx_and_mixed_listeners(self):
        with self.host():
            direct = r.create_plan(OPTIONS, self.recipe)
            self.assertNotIn("ingress", direct)
            self.assertEqual([80, 443, 3478, 5349, 50010, 8081], direct["ports"]["tcp"])
        with self.host(listener(80, "nginx") + listener(443, "nginx")):
            self.assertEqual(r.SHARED_NGINX, r.create_plan(OPTIONS, self.recipe)["ingress"])
        with self.host(listener(80, "nginx") + listener(443, "caddy") + listener(19080, "other")):
            plan = r.create_plan(OPTIONS, self.recipe)
            self.assertEqual(dict(mode="separate", httpsPort=8443, httpMode="nginx", owner443="caddy"), plan["ingress"])
            self.assertIn("add-nginx-virtual-host-and-reload", plan["actions"])
            self.assertTrue(r.check_nginx_listeners(http_only=True))
            self.rejected("PORT_OCCUPIED", r.check_nginx_listeners)

    def test_shared_nginx_skips_busy_loopback_ports_and_admin(self):
        web = listener(80, "nginx") + listener(443, "nginx")
        options = dict(OPTIONS, admin={"username": "admin", "httpsPort": 19081})
        with self.host(web + listener(19080, "other"), b"reserved 0.0.0.0:19082->9001/tcp"):
            plan = r.create_plan(options, self.recipe)
            self.assertEqual({"mode": "nginx", "loopbackPort": 19083}, plan["ingress"])
            self.assertEqual(self.recipe, r.manifest_for_plan(self.recipe, plan))
            for port in (19081, 19180, 19083.0, False):
                self.rejected("PLAN_CHANGED", r.validate_ingress,
                              dict(plan, ingress={"mode": "nginx", "loopbackPort": port}))
            self.rejected("PLAN_CHANGED", r.validate_ingress, dict(plan, options=dict(options, allowAlternateHttps=False)))
        with self.host(web, b"reserved 0.0.0.0:19080-19179->9000-9099/tcp"):
            self.rejected("NGINX_PORT_UNAVAILABLE", r.create_plan, OPTIONS, self.recipe)

    def test_owner_names_are_bounded_and_unknown_never_implies_free(self):
        for name, expected in (("", ""), ("caddy", "caddy"), ("secret/arg", ""), ("a" * 64, "")):
            with self.host(listener(443, name)):
                plan = r.create_plan(OPTIONS, self.recipe)
                self.assertEqual(plan["ingress"], dict(mode="separate", httpMode="direct", httpsPort=8443, owner443=expected))
                self.assertNotIn("add-nginx-virtual-host-and-reload", plan["actions"])
                self.assertNotIn("pid=", str(plan))
                self.assertNotIn("secret/arg", str(plan))
                self.assertEqual(self.recipe, r.manifest_for_plan(self.recipe, plan))
        with self.host(b"".join(listener(443, name) for name in ("z", "a", "a", "b", "c", "d"))):
            self.assertEqual("a,b,c,d", r.detect_ingress(OPTIONS)["owner443"])

    def test_docker_nat_port_ranges_admin_and_ignored_guest_ports(self):
        docker = (b"edge 0.0.0.0:443->9443/tcp, [::]:443->9443/tcp, 0.0.0.0:8444-8445->9001-9002/tcp\n"
                  b"internal 0.0.0.0:8099->443/tcp, 8446/tcp, [::]:8446->8446/udp\n")
        for rows in (b"", listener(443, "docker-proxy")):
            with self.host(rows, docker):
                plan = r.create_plan(dict(OPTIONS, admin={"username": "admin", "httpsPort": 8443}), self.recipe)
                self.assertEqual("docker:edge", plan["ingress"]["owner443"])
                self.assertEqual([80, 8446, 3478, 5349, 50010, 8443], plan["ports"]["tcp"])
                self.assertIn("alternate-https-port", plan["warnings"])
        with self.host(listener(443, "docker-proxy"), b"edge 0.0.0.0:443->443/tcp, [::]:8081->8000/tcp"):
            self.rejected("PORT_OCCUPIED", r.create_plan, OPTIONS, self.recipe)

    def test_non_nginx_http_never_gets_a_docker_binding(self):
        for tcp, port in ((listener(80, "apache2"), 443), (listener(80, "apache2") + listener(443, "haproxy"), 8443)):
            with self.host(tcp):
                plan = r.create_plan(OPTIONS, self.recipe)
                self.assertEqual(port, plan["ingress"]["httpsPort"])
                self.assertEqual("external", plan["ingress"]["httpMode"])
                self.assertIn("external-http-challenge-route-required", plan["warnings"])
                self.assertNotIn("add-nginx-virtual-host-and-reload", plan["actions"])

    def test_no_fallback_to_busy_admin_media_or_exhausted_ports(self):
        with self.host(listener(443) + b"".join(listener(p) for p in range(8443, 8543))):
            self.rejected("HTTPS_PORT_UNAVAILABLE", r.create_plan, OPTIONS, self.recipe)
        for port in (8081, 3478, 5349, 50010):
            with self.host(listener(443) + listener(port)):
                self.rejected("PORT_OCCUPIED", r.create_plan, OPTIONS, self.recipe)
        with self.host(listener(443), udp=b"UNCONN 0 0 *:49161 *:*\n"):
            self.rejected("PORT_OCCUPIED", r.create_plan, OPTIONS, self.recipe)
        with self.host(listener(443)):
            self.rejected("PORT_OCCUPIED", r.create_plan, dict(OPTIONS, allowAlternateHttps=False), self.recipe)
            self.rejected("INVALID_REQUEST", r.create_plan, dict(OPTIONS, allowAlternateHttps="true"), self.recipe)

    def test_unavailable_host_nginx_does_not_require_stopping_it(self):
        with self.host(listener(443, "nginx")), patch.object(r, "check_nginx_domain", side_effect=r.InstallError("NGINX_SHARED_UNAVAILABLE")):
            self.assertEqual(8443, r.create_plan(OPTIONS, self.recipe)["ingress"]["httpsPort"])

    def test_changed_facts_require_new_confirmation_before_any_installation(self):
        with self.host(listener(443, "haproxy")):
            plan = r.create_plan(OPTIONS, self.recipe, issued_at=int(time.time()))
        request = dict(plan=plan, jobId=str(uuid.uuid4()), confirmedPlanHash=plan["hash"],
                       acceptAcmeTerms=True, confirmDockerInstall=True, adminPassword="fixture-only")
        for changed in (listener(443, "haproxy") + listener(8443), listener(443, "caddy"), b""):
            with self.host(changed), patch.object(r, "lock_file", return_value=contextlib.nullcontext()), \
                    patch.object(r, "initialize_layout") as initialize:
                self.rejected("PLAN_CHANGED", r.apply, request, self.recipe, {})
                initialize.assert_not_called()

    def test_resume_rejects_rehashed_invalid_ingress_without_redetecting_ports(self):
        with self.host(listener(443)):
            plan = r.create_plan(OPTIONS, self.recipe)
        for field, value in (("httpsPort", True), ("httpsPort", 8081), ("httpsPort", 443),
                             ("httpsPort", 8444), ("owner443", "bad\nname"), ("httpMode", "proxy"), ("extra", 1)):
            changed = copy.deepcopy(plan)
            changed["ingress"][field] = value
            del changed["hash"]
            changed["hash"] = r.digest(r.canonical(changed))
            self.rejected("PLAN_CHANGED", r.manifest_for_plan, self.recipe, changed)
