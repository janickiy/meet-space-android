import importlib.util
import pathlib
import tempfile
import unittest
from unittest.mock import patch

ROOT = pathlib.Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("installer_shared_nginx", ROOT / "installer/v1/runner.py")
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)

OPTIONS = {"domain": "chat.stage.org.ru", "publicIpv4": "136.148.69.104"}
PUBLIC_SOCKETS = (
    b'LISTEN 0 511 0.0.0.0:80 0.0.0.0:* users:(("nginx",pid=100,fd=6))\n'
    b'LISTEN 0 511 0.0.0.0:443 0.0.0.0:* users:(("nginx",pid=100,fd=7))\n'
)
CONFIG = b'''# configuration file /etc/nginx/nginx.conf:
events {}
http { include /etc/nginx/sites-enabled/*; }
# configuration file /etc/nginx/sites-enabled/default:
server { listen 80 default_server; server_name _; }
# configuration file /etc/nginx/sites-enabled/mail:
server { listen 443 ssl; server_name
    "mail.janickiy.com" webmail.janickiy.com; }
# server_name chat.stage.org.ru;
'''


class SharedNginxTests(unittest.TestCase):
    def assert_error(self, code, function, *args):
        with self.assertRaises(runner.InstallError) as failure:
            function(*args)
        self.assertEqual(code, failure.exception.code)

    def test_existing_nginx_can_serve_another_domain(self):
        def command(args, **kwargs):
            if args[0] == "ss":
                return PUBLIC_SOCKETS
            if args == ["nginx", "-T"]:
                return CONFIG
            return b""

        with patch.object(runner, "run", side_effect=command), patch.object(runner, "no_symlink"):
            result = runner.detect_ingress(OPTIONS)

        self.assertEqual({"mode": "nginx", "loopbackPort": 19080}, result)

    def test_foreign_listener_is_not_eligible_for_shared_nginx(self):
        sockets = PUBLIC_SOCKETS.replace(b'"nginx",pid=100,fd=7', b'"caddy",pid=102,fd=7')
        with patch.object(runner, "run", return_value=sockets):
            self.assert_error("PORT_OCCUPIED", runner.detect_ingress, OPTIONS)

    def test_existing_target_vhost_is_blocked(self):
        for name in ('"chat.stage.org.ru"', "*.stage.org.ru", ".stage.org.ru"):
            config = CONFIG + f'\nserver {{ listen 80; server_name other.example.com\n {name}; }}'.encode()
            with patch.object(runner, "run", return_value=config), patch.object(runner, "no_symlink"):
                self.assert_error("NGINX_DOMAIN_OCCUPIED", runner.check_nginx_domain, OPTIONS)

    def test_same_name_on_an_unrelated_port_is_not_a_web_conflict(self):
        config = CONFIG + b'\nserver { listen [::]:8443 ssl; server_name chat.stage.org.ru; }'
        with patch.object(runner, "run", return_value=config), patch.object(runner, "no_symlink"):
            runner.check_nginx_domain(OPTIONS)

    def test_loopback_and_media_ports_are_still_checked(self):
        ingress = {"mode": "nginx", "loopbackPort": 19080}
        with patch.object(runner.shutil, "which", return_value="/usr/bin/ss"):
            with patch.object(runner, "run", return_value=PUBLIC_SOCKETS):
                runner.check_ports(OPTIONS, ingress)
            for port in (19080, 50010):
                sockets = PUBLIC_SOCKETS + f"LISTEN 0 511 127.0.0.1:{port} 0.0.0.0:*\n".encode()
                with patch.object(runner, "run", return_value=sockets):
                    self.assert_error("PORT_OCCUPIED", runner.check_ports, OPTIONS, ingress)

    def test_managed_vhost_forwards_only_to_loopback_and_preserves_acme(self):
        worker = object.__new__(runner.Worker)
        worker.options = OPTIONS
        worker.plan = {"ingress": {"mode": "nginx", "loopbackPort": 19080}}
        provision = worker.host_nginx_config(False)
        live = worker.host_nginx_config(True)
        self.assertIn(b"location ^~ /.well-known/acme-challenge/", provision)
        self.assertNotIn(b"ssl_certificate", provision)
        self.assertIn(b"server_name chat.stage.org.ru;", live)
        self.assertIn(b"proxy_pass http://127.0.0.1:19080;", live)
        self.assertIn(b"proxy_set_header Upgrade $http_upgrade;", live)
        self.assertNotIn(b"default_server", live)

    def test_invalid_reload_restores_the_installer_owned_vhost(self):
        worker = object.__new__(runner.Worker)
        worker.options = OPTIONS
        worker.plan = {"ingress": {"mode": "nginx", "loopbackPort": 19080}}

        with tempfile.TemporaryDirectory() as temporary, patch.object(runner, "no_symlink"):
            target = pathlib.Path(temporary) / "meetspace.conf"
            provision = worker.host_nginx_config(False)
            target.write_bytes(provision)
            with patch.object(runner, "nginx_site_path", return_value=target), \
                 patch.object(runner, "check_nginx_domain"), \
                 patch.object(runner, "reload_host_nginx", side_effect=runner.InstallError("NGINX_RELOAD_FAILED")):
                self.assert_error("NGINX_RELOAD_FAILED", worker.publish_host_nginx, True)
            self.assertEqual(provision, target.read_bytes())
