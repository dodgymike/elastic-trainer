#!/usr/bin/env python3
"""Tests for check-plan.py. Every plan is invented here.   python3 backend/scripts/test_check_plan.py"""
import contextlib
import importlib.util
import io
import json
import pathlib
import subprocess
import sys
import tempfile
import types
import unittest
from unittest import mock

CHECK = pathlib.Path(__file__).with_name("check-plan.py")
OURS = "elastic-trainer-dev-"
MARK = "Sup3rSecretMarker"
TAGS = {"project": "elastic-trainer", "environment": "dev"}
FOREIGN = ["other-project-dev-api", "elastic-trainer-prod-api", "elastic-trainer-development-x",
           "elastic-trainer-devx", "elastic-trainer-dev", "x-elastic-trainer-dev-api"]
PROTECTED = ["aws_dynamodb_table", "aws_dynamodb_table_replica", "aws_dynamodb_global_table", "aws_kms_key",
             "aws_kms_external_key", "aws_kms_replica_key", "aws_kms_replica_external_key", "aws_secretsmanager_secret"]
DATABASES = ["aws_rds_cluster", "aws_rds_cluster_instance", "aws_rds_cluster_parameter_group", "aws_rds_global_cluster",
             "aws_db_instance", "aws_db_subnet_group", "aws_db_snapshot"]
VERSION_TYPE = "aws_secretsmanager_secret_version"
METRIC_FILTER = "aws_cloudwatch_log_metric_filter"
# Secret types that are not in the table; the last is made up.
SECRET_TYPES = ["aws_secretsmanager_secret_policy",
                "aws_secretsmanager_secret_rotation", "aws_secretsmanager_new_thing"]
REMOVALS = ("delete", "replace", "replace2", "forget", "swap")
CONTENTS = "Policies and other contents are not examined."


def arn(service, name):
    return f"arn:aws:{service}:eu-west-1:acct:{name}"


def secret_arn(name):
    return arn("secretsmanager", f"secret:{name}-AbCdEf")


# Every type in the table, as the Terraform module would name it.
VALUES = {
    "aws_apigatewayv2_api": {"name": OURS + "api"},
    "aws_apigatewayv2_integration": {"integration_type": "AWS_PROXY"},
    "aws_apigatewayv2_route": {"route_key": "$default"},
    "aws_apigatewayv2_stage": {"name": "$default", "tags": TAGS},
    "aws_budgets_budget": {"name": OURS + "monthly"},
    "aws_cloudwatch_event_rule": {"name": OURS + "sweep"},
    "aws_cloudwatch_event_target": {"target_id": OURS + "sweep", "rule": OURS + "sweep"},
    "aws_cloudwatch_log_group": {"name": OURS + "api"},
    "aws_cloudwatch_log_metric_filter": {"name": OURS + "errors", "log_group_name": OURS + "api"},
    "aws_cloudwatch_metric_alarm": {"alarm_name": OURS + "api-5xx"},
    "aws_dynamodb_table": {"name": OURS + "data"},
    "aws_iam_role": {"name": OURS + "api"},
    "aws_iam_role_policy": {"name": OURS + "api", "role": OURS + "api"},
    "aws_kms_alias": {"name": "alias/" + OURS + "mac"},
    "aws_kms_key": {"tags": TAGS},
    "aws_lambda_function": {"function_name": OURS + "api"},
    "aws_lambda_function_event_invoke_config": {"function_name": OURS + "sweep"},
    "aws_lambda_permission": {"statement_id": OURS + "api", "function_name": OURS + "api"},
    "aws_secretsmanager_secret": {"name": OURS + "db"},
    "aws_secretsmanager_secret_version": {"secret_id": secret_arn(OURS + "db")},
    "aws_sns_topic": {"name": OURS + "alarms"},
    "aws_sns_topic_policy": {"arn": arn("sns", OURS + "alarms")},
    "aws_sns_topic_subscription": {"topic_arn": arn("sns", OURS + "alarms")},
}
PARENTS = {"aws_cloudwatch_event_target": "rule", "aws_iam_role_policy": "role",
           "aws_lambda_permission": "function_name", "aws_sns_topic_policy": "arn",
           "aws_sns_topic_subscription": "topic_arn", METRIC_FILTER: "log_group_name",
           VERSION_TYPE: "secret_id"}
ACTIONS = {"create": ["create"], "update": ["update"], "delete": ["delete"], "replace": ["delete", "create"],
           "replace2": ["create", "delete"], "forget": ["forget"], "no-op": ["no-op"], "swap": ["create", "forget"]}


def rc(rtype, kind="create", values=None, address=None, unknown=None, mode="managed", **change):
    values = dict(VALUES.get(rtype, {}) if values is None else values)
    before = None if kind == "create" else values
    after = None if kind in ("delete", "forget") else values
    body = {"actions": ACTIONS.get(kind, [kind]), "before": before, "after": after,
            "after_unknown": {} if unknown is None else unknown}
    body.update(change)
    return {"address": address or f"module.service.{rtype}.it", "mode": mode, "type": rtype, "change": body}


def plan(*changes, **extra):
    return {"format_version": "1.2", "resource_changes": list(changes)} | extra


def load_module():
    spec = importlib.util.spec_from_file_location("check_plan", CHECK)
    module = importlib.util.module_from_spec(spec)
    with mock.patch.object(sys, "dont_write_bytecode", True):
        spec.loader.exec_module(module)
    return module


MODULE = load_module()


def in_process(argv, data):
    """What running the script would give. An exception that escapes main() fails the calling test."""
    out, err = io.StringIO(), io.StringIO()
    stdin = types.SimpleNamespace(buffer=io.BytesIO(data))
    with mock.patch.object(sys, "stdin", stdin), contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        try:
            code = MODULE.main(argv)
        except SystemExit as stop:  # usage errors and --help
            code = stop.code
    return code, out.getvalue(), err.getvalue()


class Runner(unittest.TestCase):
    # Cases run in this process; a class with real = True starts the script instead.
    real = False

    def run_check(self, data, *args, path="-", project="elastic-trainer", environment="dev"):
        if not isinstance(data, bytes):
            data = json.dumps(data).encode()
        argv = ["--project", project, "--environment", environment, *args]
        if path is not None:
            argv.append(path)
        if self.real:
            done = subprocess.run([sys.executable, str(CHECK), *argv], input=data, capture_output=True, timeout=30)
            code, out, err = done.returncode, done.stdout.decode(), done.stderr.decode()
        else:
            code, out, err = in_process(argv, data)
        self.assertNotIn(MARK, out + err)
        self.assertNotIn("Traceback", err)
        return code, out, err

    def passes(self, data, *args):
        code, out, err = self.run_check(data, *args)
        self.assertEqual((code, out.splitlines()[-2:]), (0, [CONTENTS, "PASS"]), out + err)
        return out

    def refused(self, data, message, *args):
        code, out, err = self.run_check(data, *args)
        self.assertEqual((code, out.splitlines()[-2:]), (1, [CONTENTS, "REFUSED"]), out + err)
        self.assertIn(message, out)
        return out

    def problems(self, data, *args):
        """The reasons for a refusal, all of them."""
        out = self.refused(data, "\nproblems:\n", *args)
        return [line.strip() for line in out.split("\nproblems:\n")[1].splitlines()[:-2]]


class Case(Runner):
    def test_first_deploy_of_every_type(self):
        changes = [rc(rtype) for rtype in VALUES]
        # On a first deploy links to resources that do not exist yet are unknown.
        for change in changes:
            link = PARENTS.get(change["type"])
            if link:
                change["change"]["after"] = {k: v for k, v in change["change"]["after"].items() if k != link}
                change["change"]["after_unknown"] = {link: True}
        out = self.passes(plan(*changes))
        self.assertIn(f"create: {len(VALUES)}, update: 0, delete: 0, replace: 0", out)
        unchecked = out.split("NOT CHECKED, read these yourself:\n")[1]
        for rtype, link in PARENTS.items():
            self.assertIn(f"{rtype}.it: {link} is not checkable until applied", unchecked)
        for rtype in ("aws_apigatewayv2_integration", "aws_apigatewayv2_route"):
            self.assertIn(f"{rtype}.it: {rtype} has no name or tags to check", unchecked)
        self.assertEqual(unchecked.count("\n  "), len(PARENTS) + 2 - 1)

    def test_empty_plans(self):
        # The second is what `terraform show -json` prints for a plan of an empty configuration.
        for data in (plan(), {"format_version": "1.0", "planned_values": {}},
                     {"format_version": "1.0", "planned_values": {"root_module": {}}}):
            self.assertIn("create: 0, update: 0, delete: 0, replace: 0", self.passes(data))

    def test_tables_keys_and_secrets_are_never_removed(self):
        for rtype in PROTECTED:
            for kind in ("delete", "replace", "replace2", "forget", "swap"):
                with self.subTest(rtype=rtype, kind=kind):
                    change = rc(rtype, kind, values={"name": OURS + "data", "tags": TAGS})
                    for args in ((), ("--allow-delete", change["address"])):
                        self.refused(plan(change), "must never be deleted, replaced or forgotten", *args)

    def test_databases_are_refused_for_every_action(self):
        ours = {"name": OURS + "db", "identifier": OURS + "db", "cluster_identifier": OURS + "db", "tags": TAGS}
        changes = [(kind, {}) for kind in ACTIONS] + [(kind, {"importing": {"id": OURS + "db"}})
                                                      for kind in ("no-op", "update", "create")]
        for rtype in DATABASES:
            for kind, extra in changes:
                with self.subTest(rtype=rtype, kind=kind, importing=bool(extra)):
                    change = rc(rtype, kind, values=ours, **extra)
                    for args in ((), ("--allow-delete", change["address"])):
                        out = self.refused(plan(change), "database resources are not allowed in this plan", *args)
                        self.assertNotIn("add it there", out)
                        if args and kind in REMOVALS:
                            self.assertNotIn("matches no delete", out)

    def test_database_data_sources_are_fine(self):
        data = [rc(rtype, "read", values={"arn": MARK}, mode="data") for rtype in DATABASES]
        data += [rc(rtype, "no-op", values={"arn": MARK}, mode="data") for rtype in DATABASES]
        out = self.passes(plan(*data, rc("aws_iam_role")))
        self.assertIn(f"data sources ignored: {2 * len(DATABASES)}", out)

    def test_a_secret_needs_our_name(self):
        rtype = "aws_secretsmanager_secret"
        for kind in ("create", "update", "no-op"):
            self.passes(plan(rc(rtype, kind)))
        for name in FOREIGN:
            self.refused(plan(rc(rtype, values={"name": name})), "name is not ours")
        self.refused(plan(rc(rtype, values={"tags": TAGS})), "name is missing")
        self.refused(plan(rc(rtype, unknown={"name": True})), "name is not known")

    def test_no_secrets_manager_type_is_removed(self):
        for rtype in SECRET_TYPES:
            for kind in REMOVALS:
                with self.subTest(rtype=rtype, kind=kind):
                    change = rc(rtype, kind, values={"name": OURS + "db"})
                    for args in ((), ("--allow-delete", change["address"])):
                        self.refused(plan(change), "must never be deleted, replaced or forgotten", *args)
            with self.subTest(rtype=rtype, kind="create"):
                self.refused(plan(rc(rtype, values={"name": OURS + "db"})), "is not in the table")

    def test_a_secret_version_replace_needs_the_exact_address(self):
        for kind in ("replace", "replace2"):
            with self.subTest(kind):
                change = rc(VERSION_TYPE, kind)
                out = self.refused(plan(change), "replace needs --allow-delete with this exact address")
                self.assertNotIn("must never be", out)
                self.passes(plan(change), "--allow-delete", change["address"])
                self.refused(plan(change), "needs --allow-delete", "--allow-delete", VERSION_TYPE + ".it")

    def test_a_secret_version_is_never_deleted_or_forgotten(self):
        for kind in ("delete", "forget", "swap"):
            with self.subTest(kind):
                change = rc(VERSION_TYPE, kind)
                for args in ((), ("--allow-delete", change["address"])):
                    self.refused(plan(change), "must never be deleted, replaced or forgotten", *args)

    def test_a_secret_version_needs_our_secret(self):
        # Only the last ':' segment of secret_id counts.
        for value in (OURS + "db", secret_arn(OURS + "db")):
            self.passes(plan(rc(VERSION_TYPE, values={"secret_id": value})))
        foreign = [secret_arn(name) for name in FOREIGN[:2]] + [OURS + "db:other",
                   arn("secretsmanager", OURS + "x:y"), ""]
        for value in foreign:
            for kind in ("create", "update", "replace"):
                with self.subTest(value=value, kind=kind):
                    change = rc(VERSION_TYPE, kind, values={"secret_id": value})
                    args = ("--allow-delete", change["address"]) if kind == "replace" else ()
                    self.refused(plan(change), "secret_id is not ours", *args)
        self.refused(plan(rc(VERSION_TYPE, values={})), "secret_id is missing")

    def test_new_paths_print_no_value(self):
        hidden = {"secret_string": MARK, "secret_binary": MARK, "version_id": MARK, "pattern": MARK,
                  "metric_transformation": [{"name": MARK, "namespace": MARK}]}
        for rtype in (VERSION_TYPE, METRIC_FILTER):
            ours = VALUES[rtype] | hidden
            foreign = {k: secret_arn(MARK) if k == "secret_id" else MARK for k in VALUES[rtype]} | hidden
            for values in (ours, foreign):
                for kind in ACTIONS:
                    change = rc(rtype, kind, values=values, address=f'{rtype}.it["{MARK}@example.com"]',
                                unknown={PARENTS[rtype]: True} if kind == "create" else None)
                    for args in ((), ("--allow-delete", change["address"])):
                        with self.subTest(rtype=rtype, kind=kind, ours=values is ours, allow=bool(args)):
                            self.run_check(plan(change), *args)  # asserts that MARK is not printed

    def test_a_kms_key_must_not_be_disabled(self):
        disabled, enabled = ({"tags": TAGS, "is_enabled": flag} for flag in (False, True))
        for kind in ("create", "update", "replace"):
            with self.subTest(kind):
                change = rc("aws_kms_key", kind, values=disabled)
                args = ("--allow-delete", change["address"]) if kind == "replace" else ()
                self.refused(plan(change), "aws_kms_key.it: a KMS key must not be disabled", *args)
        change = rc("aws_kms_key", "update", values=enabled)
        change["change"]["after"] = disabled
        self.refused(plan(change), "must not be disabled")
        change["change"]["before"], change["change"]["after"] = disabled, enabled
        self.passes(plan(change))
        self.refused(plan(rc("aws_kms_key", "no-op", values=disabled, importing={"id": MARK})), "must not be disabled")

    def test_updates_of_keys_and_secrets_are_listed_as_not_checked(self):
        for rtype in ("aws_kms_key", "aws_kms_alias", "aws_secretsmanager_secret", VERSION_TYPE):
            with self.subTest(rtype):
                out = self.passes(plan(rc(rtype, "update")))
                self.assertIn(f"{rtype}.it: contents changed", out.split("NOT CHECKED, read these yourself:\n")[1])
                for kind in ("create", "no-op"):
                    self.assertNotIn("contents changed", self.passes(plan(rc(rtype, kind))))
        for rtype in SECRET_TYPES + ["aws_kms_external_key"]:
            with self.subTest(rtype):
                self.refused(plan(rc(rtype, "update", values={})), f"{rtype}.it: contents changed")
        self.assertNotIn("contents changed", self.passes(plan(rc("aws_iam_role", "update"))))

    def test_a_new_value_on_an_existing_secret_is_listed(self):
        listed = f"{VERSION_TYPE}.it: a new value on an existing secret"
        self.assertIn(listed, self.passes(plan(rc(VERSION_TYPE))))
        # On a first deploy the secret does not exist yet.
        out = self.passes(plan(rc(VERSION_TYPE, values={}, unknown={"secret_id": True})))
        self.assertNotIn("a new value", out)
        out = self.passes(plan(rc(VERSION_TYPE, unknown={"secret_id": True})))
        self.assertNotIn("a new value", out)
        self.assertNotIn("a new value", self.passes(plan(rc(VERSION_TYPE, "no-op"))))

    def test_a_replaced_secret_version_keeps_the_same_known_secret(self):
        message = "a replaced secret version must keep the same, known secret_id"
        ours, other = ({"secret_id": secret_arn(OURS + name)} for name in ("db", "other"))
        for kind in ("replace", "replace2"):
            for label, before, after, unknown in (
                    ("different", ours, other, {}), ("short form", ours, {"secret_id": OURS + "db"}, {}),
                    ("unknown", ours, {}, {"secret_id": True}), ("marked unknown", ours, ours, {"secret_id": True}),
                    ("all unknown", ours, ours, True), ("empty", {"secret_id": ""}, {"secret_id": ""}, {}),
                    ("no old value", {}, ours, {}), ("no values", {}, {}, {})):
                with self.subTest(kind=kind, case=label):
                    change = rc(VERSION_TYPE, kind, unknown=unknown)
                    change["change"]["before"], change["change"]["after"] = before, after
                    self.refused(plan(change), message, "--allow-delete", change["address"])

    def test_other_removals_need_the_exact_address(self):
        for kind in ("delete", "replace", "replace2", "forget", "swap"):
            with self.subTest(kind):
                change = rc("aws_iam_role", kind, address='module.service.aws_iam_role.it["a"]')
                address = change["address"]
                self.refused(plan(change), "needs --allow-delete with this exact address")
                self.passes(plan(change), "--allow-delete", address)
                for wrong in ('module.service.aws_iam_role.it', 'aws_iam_role.it["a"]', address + " ",
                              'module.service.aws_iam_role.it["b"]', "*"):
                    out = self.refused(plan(change), "matches no delete", "--allow-delete", wrong)
                    self.assertIn("needs --allow-delete", out)

    def test_stale_allow_delete(self):
        for kind in ("update", "no-op", "create"):
            change = rc("aws_iam_role", kind)
            self.refused(plan(change), "matches no delete, replace or forget", "--allow-delete", change["address"])
        self.refused(plan(), "matches no delete", "--allow-delete", "aws_iam_role.gone")

    def test_several_allow_deletes(self):
        changes = [rc("aws_iam_role", "delete"), rc("aws_sns_topic", "delete")]
        self.passes(plan(*changes), "--allow-delete", changes[0]["address"], "--allow-delete", changes[1]["address"])

    def test_foreign_names(self):
        for rtype, attr in (("aws_iam_role", "name"), ("aws_lambda_function", "function_name"),
                            ("aws_cloudwatch_metric_alarm", "alarm_name"), ("aws_dynamodb_table", "name"),
                            ("aws_secretsmanager_secret", "name"), (METRIC_FILTER, "name")):
            for name in FOREIGN + [MARK]:
                for side in ("before", "after"):
                    with self.subTest(rtype=rtype, name=name, side=side):
                        change = rc(rtype, "update")
                        change["change"][side] = {attr: name}
                        self.refused(plan(change), f"{attr} is not ours ({side})")

    def test_every_named_type_refuses_a_foreign_name(self):
        for rtype, values in VALUES.items():
            for attr in values:
                if rtype in ("aws_apigatewayv2_integration", "aws_apigatewayv2_route") or (
                        attr == "name" and rtype == "aws_apigatewayv2_stage"):
                    continue
                with self.subTest(rtype=rtype, attr=attr):
                    foreign = {"project": "elastic-trainer", "environment": "prod"}
                    bad = foreign if attr == "tags" else "elastic-trainer-prod-x"
                    self.refused(plan(rc(rtype, values=values | {attr: bad})), "not ours")
                    missing = {k: v for k, v in values.items() if k != attr}
                    self.refused(plan(rc(rtype, values=missing)), "missing" if attr != "tags" else "not ours")

    def test_alias_needs_the_alias_prefix(self):
        for name in (OURS + "mac", "alias/elastic-trainer-prod-mac", "alias/aws/dynamodb"):
            self.refused(plan(rc("aws_kms_alias", values={"name": name})), "name is not ours")

    def test_tags(self):
        for tags in ({}, None, "x", {"project": "elastic-trainer"}, {"environment": "dev"},
                     {"project": MARK, "environment": "dev"}, {"project": "elastic-trainer", "environment": "devx"}):
            with self.subTest(tags=tags):
                self.refused(plan(rc("aws_kms_key", values={"tags": tags})), "tags are not ours")
        self.passes(plan(rc("aws_kms_key", values={"tags": TAGS | {"owner": MARK}})))
        # Unknown keys beside the two we read do not matter.
        self.passes(plan(rc("aws_kms_key", unknown={"tags": {"owner": True}})))
        for unknown in (True, {"tags": True}, {"tags": {"project": True}}, {"tags": {"environment": True}}):
            with self.subTest(unknown=unknown):
                self.refused(plan(rc("aws_kms_key", unknown=unknown)), "tags is not known")

    def test_parent_links(self):
        for rtype, link in PARENTS.items():
            foreign = "elastic-trainer-prod-x"
            wrap = {"secret_id": secret_arn, "arn": lambda n: arn("sns", n),
                    "topic_arn": lambda n: arn("sns", n)}.get(link, str)
            with self.subTest(rtype):
                self.passes(plan(rc(rtype)))
                bad = VALUES[rtype] | {link: wrap(foreign)}
                self.refused(plan(rc(rtype, values=bad)), f"{link} is not ours")
                self.refused(plan(rc(rtype, "delete", values=bad)), f"{link} is not ours (before)",
                             "--allow-delete", f"module.service.{rtype}.it")
                out = self.passes(plan(rc(rtype, unknown={link: True})))
                self.assertIn(f"{link} is not checkable until applied", out)
                # The old value of a link is known and still checked when the new one is not.
                change = rc(rtype, "update", values=bad, unknown={link: True})
                self.refused(plan(change), f"{link} is not ours (before)")

    def test_unknown_primary_name(self):
        for rtype, attr in (("aws_iam_role", "name"), ("aws_iam_role_policy", "name"),
                            ("aws_lambda_permission", "statement_id"), ("aws_cloudwatch_event_target", "target_id"),
                            (METRIC_FILTER, "name")):
            with self.subTest(rtype):
                self.refused(plan(rc(rtype, unknown={attr: True})), f"{attr} is not known")
                self.refused(plan(rc(rtype, unknown=True)), f"{attr} is not known")

    def test_unknown_type(self):
        for kind in ("create", "update", "delete"):
            change = rc("aws_s3_bucket", kind, values={"bucket": MARK})
            args = ("--allow-delete", change["address"]) if kind == "delete" else ()
            self.refused(plan(change), "type aws_s3_bucket is not in the table", *args)
        self.refused(plan(rc(MARK, address="x.y")), "type (unprintable) is not in the table")
        # An untouched resource of another type is left alone.
        self.passes(plan(rc("aws_s3_bucket", "no-op", values={"bucket": MARK})))

    def test_imports(self):
        for kind in ("no-op", "update", "create"):
            with self.subTest(kind):
                out = self.passes(plan(rc("aws_iam_role", kind, importing={"id": MARK})))
                self.assertIn("import: 1", out)
                bad = rc("aws_iam_role", kind, values={"name": MARK}, importing={"id": MARK})
                self.refused(plan(bad), "name is not ours")
        missing = rc("aws_iam_role", "no-op", importing={"id": MARK}, after=None)
        self.refused(plan(missing), "before or after is missing")

    def test_missing_side(self):
        for kind, side in (("create", "after"), ("update", "before"), ("update", "after"), ("delete", "before")):
            change = rc("aws_iam_role", kind)
            change["change"][side] = None
            args = ("--allow-delete", change["address"]) if kind == "delete" else ()
            self.refused(plan(change), "before or after is missing", *args)

    def test_data_sources_are_counted_and_ignored(self):
        data = rc("aws_caller_identity", "read", values={"account_id": MARK}, mode="data")
        out = self.passes(plan(data, data))
        self.assertIn("data sources ignored: 2", out)
        self.assertIn("create: 0", out)

    def test_unknown_mode_and_actions(self):
        self.refused(plan(rc("aws_iam_role", mode=MARK)), "unknown mode")
        for actions in ([], ["read"], [MARK], ["delete", "create", "delete"], ["create", "update"]):
            self.refused(plan(rc("aws_iam_role", actions=actions)), "unknown actions")

    def test_plan_level_problems(self):
        for extra, message in (({"errored": True}, "the plan errored"), ({"errored": MARK}, "the plan errored"),
                               ({"complete": False}, "not complete"), ({"complete": None}, "not complete"),
                               ({"deferred_changes": [{"reason": MARK}]}, "has deferred_changes"),
                               ({"deferred_action_invocations": [{"x": MARK}]}, "has deferred_action_invocations"),
                               ({"action_invocations": [{"x": MARK}]}, "has action_invocations")):
            with self.subTest(extra=extra):
                self.refused(plan(rc("aws_iam_role"), **extra), message)
        self.passes(plan(errored=False, complete=True, deferred_changes=[], action_invocations=None))

    def test_no_value_is_printed(self):
        secret = {"environment": [{"variables": {"KEY": MARK}}], "description": MARK}
        noise = {
            "variables": {"v": {"value": MARK}}, "prior_state": {"values": {"x": MARK}},
            "planned_values": {"outputs": {"o": {"value": MARK}}},
            "output_changes": {"o": {"actions": ["create"], "after": MARK}}, "configuration": {"x": MARK},
        }
        good = [rc(t, values=v | secret, after_sensitive={MARK: True}) for t, v in VALUES.items()]
        self.passes(plan(*good, **noise))
        bad = []
        for rtype, values in VALUES.items():
            wrong = {k: {"project": MARK, "environment": MARK} if k == "tags" else MARK + k for k in values}
            bad.append(rc(rtype, "delete", values=wrong | secret))
            bad.append(rc(rtype, "update", values=wrong | secret, address=f"{rtype}.u"))
        self.refused(plan(*bad, **noise), "not ours")

    def test_no_database_or_secret_value_is_printed(self):
        values = {"name": MARK, "secret_string": MARK, "master_password": MARK, "identifier": MARK,
                  "tags": {"project": MARK, "environment": MARK},
                  "secret_id": secret_arn(MARK)}
        changes, allow = [], []
        for number, rtype in enumerate(DATABASES + SECRET_TYPES + [VERSION_TYPE, "aws_secretsmanager_secret"]):
            for kind in ACTIONS:
                address = f'{rtype}.{kind}_{number}["{MARK}@example.com"]'
                changes.append(rc(rtype, kind, values=values, address=address, importing={"id": MARK},
                                  after_sensitive={MARK: True}))
                if kind in REMOVALS:
                    allow += ["--allow-delete", address]
        for args in ((), allow):
            out = self.refused(plan(*changes), "[*]", *args)
            self.assertIn("database resources are not allowed in this plan", out)
            self.assertIn("must never be deleted, replaced or forgotten", out)

    def test_for_each_keys_are_masked(self):
        long_digits = "7" * 12
        hidden = [f'["{MARK}@example.com"]', f'["{MARK} with space"]', f'["{MARK}\\"]["]', f'["{MARK}/x"]',
                  f'["{MARK}{long_digits}"]', f'["{MARK * 3}"]', f"[{long_digits}]", f'["{MARK}\\n"]', '[""]']
        for index in hidden:
            with self.subTest(index=index):
                change = rc("aws_iam_role", "delete", address="aws_iam_role.it" + index)
                out = self.refused(plan(change), "aws_iam_role.it[*]")
                self.assertNotIn(long_digits, out)
                out = self.refused(plan(), "aws_iam_role.it[*]", "--allow-delete", change["address"])
                self.assertNotIn(long_digits, out)
        for index in ('["api-errors_1"]', "[0]"):
            change = rc("aws_iam_role", address="aws_iam_role.it" + index)
            self.assertIn("aws_iam_role.it" + index, self.passes(plan(change)))
        for address in (f"aws_iam_role.it {MARK}", f"aws_iam_role.it\n{MARK}", f'aws_iam_role.it["{MARK}'):
            self.refused(plan(rc("aws_iam_role", "delete", address=address)), "(unprintable address)")

    def test_unusable_input(self):
        good = rc("aws_iam_role", values={"name": MARK})
        cases = [
            b"", MARK.encode(), b'{"a": "' + MARK.encode(), b"\xff\xfe" + MARK.encode(),
            json.dumps(plan(good)).encode("utf-16"), b"[" * 100000,
            b'{"format_version": "1.0", "n": ' + b"9" * 5000 + b"}",
            f'{{"format_version":"1.0","{MARK}":1,"{MARK}":2}}'.encode(),
            # What `terraform show -json` prints for an empty state rather than a plan.
            {"format_version": "1.0"},
            [MARK], MARK, 1, None, {}, {"resource_changes": []}, {"format_version": MARK},
            {"format_version": "2.0"}, {"format_version": 1.0}, {"format_version": "1.0", "values": {MARK: 1}},
            {"format_version": "1.0", "planned_values": {"outputs": {MARK: 1}}},
            {"format_version": "1.0", "planned_values": {}, "values": {}},
            {"format_version": "1.0", "resource_changes": {MARK: 1}},
            {"format_version": "1.0", "resource_changes": None},
            plan(MARK), plan(good, []), plan({"type": "t", "change": {}}), plan({"address": "a", "change": {}}),
            plan({"address": "a", "type": "t", "change": MARK}), plan({"address": [MARK], "type": "t", "change": {}}),
            plan(rc("aws_iam_role", actions=MARK)), plan(rc("aws_iam_role", actions=[1])),
            plan(rc("aws_iam_role", after=MARK)), plan(rc("aws_iam_role", "update", before=[MARK])),
        ]
        for number, data in enumerate(cases):
            with self.subTest(number):
                raw = data if isinstance(data, bytes) else json.dumps(data).encode()
                code, out, err = self.run_check(raw)
                self.assertEqual((code, out), (2, "REFUSED\n"), err)
                self.assertTrue(err.startswith("error: "), err)

    def test_a_nested_block_of_the_wrong_shape_is_unusable(self):
        for blocks in (MARK, [MARK], {"target_domain_name": MARK}):
            with self.subTest(blocks=blocks):
                data = domain_plan(domain_name(domain_name_configuration=blocks))
                code, out, err = self.run_check(data, *ALLOW)
                self.assertEqual((code, out, err), (2, "REFUSED\n", "error: a nested block is not a list\n"))

    def test_an_unknown_kms_state_counts_as_disabled(self):
        reason = "module.service.aws_kms_key.it: a KMS key must not be disabled"
        for kind in ("create", "update", "replace"):
            with self.subTest(kind):
                change = rc("aws_kms_key", kind, values={"tags": TAGS}, unknown={"is_enabled": True})
                args = ("--allow-delete", change["address"]) if kind == "replace" else ()
                # A replace is refused for being one, too.
                self.assertEqual(self.problems(plan(change), *args)[-1], reason)
        self.assertIn(reason, self.problems(plan(rc("aws_kms_key", unknown=True))))
        self.passes(plan(rc("aws_kms_key", unknown={"is_enabled": False, "key_id": True})))

    def test_other_environment(self):
        code, out, _ = self.run_check(plan(rc("aws_iam_role")), environment="prod")
        self.assertEqual(code, 1, out)


class RealProcess(Runner):
    """The script as it is run, for what calling main() cannot show."""
    real = True

    def test_exit_codes_and_no_traceback(self):
        self.passes(plan(rc("aws_iam_role")))
        self.refused(plan(rc("aws_iam_role", values={"name": MARK})), "name is not ours")
        unusable = [b"", MARK.encode(), b"\xff\xfe" + MARK.encode(), b"[" * 100000,
                    b'{"format_version": "1.0", "n": ' + b"9" * 5000 + b"}",
                    json.dumps(plan(rc("aws_iam_role", "update", before=[MARK]))).encode()]
        for number, data in enumerate(unusable):
            with self.subTest(number):
                code, out, err = self.run_check(data)
                self.assertEqual((code, out), (2, "REFUSED\n"), err)
                self.assertTrue(err.startswith("error: "), err)

    def test_file_stdin_and_dash(self):
        data = json.dumps(plan(rc("aws_iam_role"))).encode()
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp, "plan.json")
            path.write_bytes(data)
            results = [self.run_check(b"", path=str(path)), self.run_check(data, path="-"),
                       self.run_check(data, path=None)]
            self.assertEqual([r[0] for r in results], [0, 0, 0], results)
            self.assertEqual(len({r[1] for r in results}), 1)
            for bad in (str(pathlib.Path(tmp, "absent")), tmp):
                code, out, err = self.run_check(data, path=bad)
                self.assertEqual((code, out), (2, "REFUSED\n"), err)

    def test_usage_errors(self):
        for args, kwargs in ((("--allow-del", "x"), {}), (("--nope",), {}), ((), {"project": "Elastic"}),
                             ((), {"environment": ""}), ((), {"environment": "dev.*"})):
            code, out, _ = self.run_check(plan(), *args, **kwargs)
            self.assertEqual((code, out), (2, ""))
        done = subprocess.run([sys.executable, str(CHECK)], input=b"{}", capture_output=True, timeout=30)
        self.assertEqual(done.returncode, 2)

    def test_help_says_target_plans_are_refused(self):
        done = subprocess.run([sys.executable, str(CHECK), "--help"], capture_output=True, text=True, timeout=30)
        self.assertEqual((done.returncode, done.stderr), (0, ""))
        self.assertIn("A -target plan is incomplete, so it is always refused", " ".join(done.stdout.split()))


# The custom domain, as the module's README applies it: certificate first (step 2), then the domain (step 4).
ZONE = "example.com"
HOST = "api.trainer-dev." + ZONE
SHORT = "api.trainer-dev"
OTHER = "api.trainer." + ZONE
ZONE_ID = "zone-fixture-id"
CERT_ARN = arn("acm", "certificate/fixture")
TARGET = "d-fixture.execute-api.eu-west-1.amazonaws.com"
PROOF = "_fixture.acm-validations.aws"
OTHER_TARGET = "d-other.execute-api.eu-west-1.amazonaws.com"
OTHER_PROOF = "_other.acm-validations.aws"
API_ID = "api-fixture-id"
CERT = "module.domain.aws_acm_certificate.api"
WAITER = "module.domain.aws_acm_certificate_validation.api"
VALIDATION = "module.domain.cloudflare_record.validation"
NAME = "module.domain.aws_apigatewayv2_domain_name.api[0]"
MAPPING = "module.domain.aws_apigatewayv2_api_mapping.api[0]"
CNAME = "module.domain.cloudflare_record.api[0]"
ALLOW = ("--allow-domain", HOST)


def cert(kind="create", unknown=None, **values):
    base = {"domain_name": HOST, "validation_method": "DNS", "tags": TAGS, "arn": CERT_ARN}
    if kind == "create" and unknown is None:
        del base["arn"]
        unknown = {"arn": True, "domain_validation_options": True, "subject_alternative_names": True}
    return rc("aws_acm_certificate", kind, values=base | values, address=CERT, unknown=unknown)


def waiter(kind="no-op", unknown=None, **values):
    return rc("aws_acm_certificate_validation", kind, values={"certificate_arn": CERT_ARN} | values, address=WAITER,
              unknown=unknown)


def record(address, kind, values, unknown):
    base = {"zone_id": ZONE_ID, "type": "CNAME", "ttl": 300, "proxied": False, "allow_overwrite": False}
    values = base | values
    # The provider reports the deprecated `value` as equal to `content`.
    if "content" in values:
        values.setdefault("value", values["content"])
    return rc("cloudflare_record", kind, values=values, address=address, unknown=unknown)


def not_yet_known(change, *attrs):
    """Leave attrs out of the new values and mark them known only after apply."""
    body = change["change"]
    body["after"] = {k: v for k, v in body["after"].items() if k not in attrs}
    body["after_unknown"] = body["after_unknown"] | dict.fromkeys(attrs, True)
    return change


def validation(kind="no-op", unknown=None, **values):
    base = {"name": "_fixture." + SHORT, "content": PROOF}
    return record(VALIDATION, kind, base | values, unknown)


def cname(kind="create", unknown=None, **values):
    base = {"name": SHORT, "content": TARGET}
    return record(CNAME, kind, base | values, unknown)


def api(kind="no-op", unknown=None, **values):
    return rc("aws_apigatewayv2_api", kind, values={"name": OURS + "api", "id": API_ID} | values,
              address="module.service.aws_apigatewayv2_api.api", unknown=unknown)


def configuration(**values):
    base = {"certificate_arn": CERT_ARN, "target_domain_name": TARGET, "endpoint_type": "REGIONAL",
            "security_policy": "TLS_1_2"}
    return [base | values]


def domain_name(kind="create", unknown=None, **values):
    base = {"domain_name": HOST, "tags": TAGS, "domain_name_configuration": configuration()}
    return rc("aws_apigatewayv2_domain_name", kind, values=base | values, address=NAME, unknown=unknown)


def mapping(kind="create", unknown=None, **values):
    base = {"domain_name": HOST, "stage": "$default", "api_id": API_ID,
            "api_mapping_key": None if kind == "create" else ""}
    return rc("aws_apigatewayv2_api_mapping", kind, values=base | values, address=MAPPING, unknown=unknown)


def new_validation():
    """The record as the first plan shows it: ACM's values are not known yet."""
    return not_yet_known(validation("create"), "name", "type", "content", "value")


def step2():
    pending = not_yet_known(waiter("create"), "certificate_arn")
    return [cert(), new_validation(), pending,
            rc("aws_cloudwatch_metric_alarm", values={"alarm_name": OURS + "certificate-expiry", "tags": TAGS},
               address="module.domain.aws_cloudwatch_metric_alarm.certificate_expiry")]


def new_domain_name():
    """The API domain as a plan creates it: its target is not known yet."""
    change = domain_name(domain_name_configuration=[{
        "certificate_arn": CERT_ARN, "endpoint_type": "REGIONAL", "security_policy": "TLS_1_2"}])
    change["change"]["after_unknown"] = {
        "id": True, "domain_name_configuration": [{"target_domain_name": True, "hosted_zone_id": True}]}
    return change


def step4():
    return [cert("no-op"), waiter(), validation(), api(), new_domain_name(),
            not_yet_known(mapping(), "domain_name"), not_yet_known(cname(), "content", "value")]


def in_place():
    """The untouched resources the domain rules compare with, once everything has been applied."""
    return [cert("no-op"), api(), domain_name("no-op")]


def every_domain_type():
    return [cert(), waiter("create"), domain_name(), mapping(), cname(), validation("create")]


def domain_plan(*changes, zones=((ZONE_ID, ZONE),), mode="data", **extra):
    found = [{"mode": mode, "type": "cloudflare_zone", "values": {"id": i, "name": n}} for i, n in zones]
    state = {"values": {"root_module": {"child_modules": [{"child_modules": [{"resources": found}]}]}}}
    return plan(*changes, prior_state=state, **extra)


class Domain(Runner):
    def run_check(self, data, *args, **kwargs):
        code, out, err = super().run_check(data, *args, **kwargs)
        for value in (ZONE, ZONE_ID, "arn:", "d-fixture", "d-other", "_fixture", "_other", API_ID, "203.0.113.7"):
            self.assertNotIn(value, out + err)
        return code, out, err

    def not_ours(self, change, message, *args, **kwargs):
        return self.refused(domain_plan(change, **kwargs), message, *ALLOW, *args)

    def test_the_two_apply_steps_pass(self):
        for changes, created in ((step2(), 4), (step4(), 3)):
            out = self.passes(domain_plan(*changes), *ALLOW)
            self.assertIn(f"create: {created}, update: 0, delete: 0, replace: 0", out)
        for attr in ("name", "type", "content"):
            self.assertIn(f"{VALIDATION}: {attr} is known only after apply", self.passes(domain_plan(*step2()), *ALLOW))
        out = self.passes(domain_plan(*step2()), *ALLOW)
        self.assertIn(f"{WAITER}: certificate_arn is known only after apply", out)
        self.assertIn(f"{CERT}: subject_alternative_names is known only after apply", out)
        out = self.passes(domain_plan(*step4()), *ALLOW)
        self.assertIn(f"{MAPPING}: domain_name is known only after apply", out)
        self.assertIn(f"{CNAME}: content is known only after apply", out)

    def test_every_value_known(self):
        out = self.passes(domain_plan(cert("update", subject_alternative_names=[HOST, None]), waiter("create"),
                                      domain_name(), mapping(), cname(), validation("create"), api()), *ALLOW)
        self.assertNotIn("known only after apply", out)

    def test_nothing_changes_without_allow_domain(self):
        others = ("cloudflare_zone_settings_override", "cloudflare_zone", "cloudflare_something")
        changes = every_domain_type() + [rc(rtype, values={}) for rtype in others]
        for change in changes:
            for kind in ACTIONS:
                if kind == "no-op":
                    continue
                with self.subTest(address=change["address"], kind=kind):
                    moved = rc(change["type"], kind, values=change["change"]["after"], address=change["address"])
                    args = ("--allow-delete", moved["address"]) if kind in REMOVALS else ()
                    self.refused(domain_plan(moved), "a domain resource can only change with --allow-domain", *args)
        self.refused(domain_plan(rc("cloudflare_record", "no-op", values={}, importing={"id": MARK})),
                     "can only change with --allow-domain")

    def test_no_ops_pass_without_allow_domain(self):
        changes = [rc(c["type"], "no-op", values=c["change"]["after"], address=c["address"])
                   for c in every_domain_type()]
        self.passes(domain_plan(*changes))

    def test_a_stale_allow_domain(self):
        for changes in ((), (rc("aws_iam_role"),), (cname("no-op"), validation(), cert("no-op"))):
            self.refused(domain_plan(*changes), "--allow-domain matches no change in the plan", *ALLOW)

    def test_malformed_hostnames(self):
        for text in ("", "example.com", "api", HOST + ".", "Api.trainer-dev." + ZONE, "https://" + HOST,
                     "api..example.com", "-api.trainer.example.com", "api-.trainer.example.com",
                     "*.trainer.example.com",
                     "api_x.trainer.example.com", "a" * 64 + ".trainer.example.com", ".".join(["a" * 63] * 4)):
            with self.subTest(text):
                code, out, _ = self.run_check(domain_plan(cname()), "--allow-domain=" + text)
                self.assertEqual((code, out), (2, ""))
        code, out, _ = self.run_check(domain_plan(cname()), *ALLOW, *ALLOW)
        self.assertEqual((code, out), (2, ""))

    def test_the_hostname_is_the_one_in_the_certificate_name_and_mapping(self):
        for make, message in ((cert, "domain_name is not"), (domain_name, "domain_name is not"),
                              (mapping, "domain_name is not")):
            for name in (OTHER, ZONE, "x." + HOST, MARK, None):
                with self.subTest(make=make.__name__, name=name):
                    self.not_ours(make(domain_name=name), message)
            # The old value counts too.
            change = make("update")
            change["change"]["before"] = change["change"]["before"] | {"domain_name": OTHER}
            self.not_ours(change, "domain_name is not the --allow-domain name (before)")
        for make in (cert, domain_name):
            self.not_ours(make(unknown={"domain_name": True}), "domain_name is not")

    def test_extra_subject_alternative_names(self):
        for names in ([HOST, OTHER], [ZONE], ["*." + HOST], [MARK], MARK):
            with self.subTest(names=names):
                self.not_ours(cert(subject_alternative_names=names), "subject_alternative_names holds another name")

    def test_a_foreign_certificate_arn(self):
        foreign = arn("acm", "certificate/foreign")
        for value in (foreign, "", None):
            with self.subTest(value=value):
                self.not_ours(waiter("create", certificate_arn=value), "certificate_arn is not")
                self.refused(domain_plan(cert("no-op"), waiter("create", certificate_arn=value)),
                             "certificate_arn is not", *ALLOW)
        # Only the hostname's own certificate counts.
        other = cert("no-op", domain_name=OTHER, arn=foreign)
        self.refused(domain_plan(other, waiter("create", certificate_arn=foreign)), "certificate_arn is not", *ALLOW)
        data = rc("aws_acm_certificate", "read", values={"domain_name": HOST, "arn": foreign}, mode="data")
        self.refused(domain_plan(data, waiter("create", certificate_arn=foreign)), "certificate_arn is not", *ALLOW)

    def test_record_names_relative_and_full(self):
        for host, proof in ((SHORT, "_fixture." + SHORT), (HOST, "_fixture." + HOST)):
            with self.subTest(host=host):
                self.passes(domain_plan(cname(name=host), validation("create", name=proof), *in_place()), *ALLOW)

    def test_wrong_records(self):
        message = "not the hostname's CNAME or validation record"
        names = ("api", "api." + ZONE, "api.trainer", OTHER, "x." + SHORT, "x." + HOST, "www", "@", ZONE, MARK,
                 "_fixture", "_fixture.api", "_fixture.api." + ZONE, "_fixture." + OTHER, "_a._b." + SHORT,
                 "_." + SHORT, "fixture." + SHORT, HOST + ".", None)
        for name in names:
            with self.subTest(name=name):
                self.not_ours(cname(name=name), message)
        for make in (cname, validation):
            for kind in ("A", "AAAA", "TXT", "NS", MARK, None):
                with self.subTest(make=make.__name__, type=kind):
                    self.not_ours(make("create", type=kind), message)
        self.not_ours(cname(unknown={"type": True}), message)
        self.not_ours(cname("update", unknown={"name": True}), message)

    def test_an_unknown_name_does_not_allow_another_record_type(self):
        for kind in ("A", "TXT", "MX", "NS"):
            with self.subTest(kind):
                change = new_validation()
                change["change"]["after"]["type"] = kind
                del change["change"]["after_unknown"]["type"]
                self.not_ours(change, "cloudflare_record.validation")

    def test_wrong_content(self):
        for make, others in ((cname, (PROOF,)), (validation, (TARGET,))):
            for content in (*others, "203.0.113.7", ZONE, "d-fixture.execute-api.us-east-1.amazonaws.com",
                            TARGET + ".example.com", PROOF + ".", MARK, "", None):
                with self.subTest(make=make.__name__, content=content):
                    self.not_ours(make("create", content=content), "content is not an expected target")

    def test_proxied_must_be_false(self):
        for make in (cname, validation):
            for label, change in (("true", make("create", proxied=True)), ("null", make("create", proxied=None)),
                                  ("string", make("create", proxied=MARK)), ("zero", make("create", proxied=0)),
                                  ("unknown", make("create", unknown={"proxied": True}))):
                with self.subTest(make=make.__name__, case=label):
                    self.not_ours(change, "proxied must be known and false")
            change = make("create")
            del change["change"]["after"]["proxied"]
            self.not_ours(change, "proxied must be known and false")

    def test_zones(self):
        message = "not the hostname's CNAME or validation record"
        for make in (cname, validation):
            with self.subTest(make.__name__):
                self.not_ours(make("create", zone_id="zone-other"), message)
                self.not_ours(make("create", zone_id="zone-other"), message,
                              zones=((ZONE_ID, ZONE), ("zone-other", "example.org")))
                self.not_ours(make("create", zone_id=None), message)
                self.not_ours(make("create", unknown={"zone_id": True}), message)
                self.not_ours(make("create"), message, zones=())
                self.not_ours(make("create"), message, zones=((ZONE_ID, "example.org"),))
                self.not_ours(make("create"), message, zones=((ZONE_ID, "ample.com"),))
                self.not_ours(make("create"), message, mode="managed")
        self.refused(plan(cname()), message, *ALLOW)

    def test_other_cloudflare_types(self):
        for rtype in ("cloudflare_dns_record", "cloudflare_zone", "cloudflare_zone_settings_override",
                      "cloudflare_page_rule", "cloudflare_workers_route"):
            with self.subTest(rtype):
                change = rc(rtype, values=cname()["change"]["after"])
                self.not_ours(change, "this Cloudflare type is not allowed")

    def test_one_record_of_each_kind(self):
        def again(change):
            return change | {"address": change["address"] + "[1]"}

        both = [cname(), validation("create"), *in_place()]
        self.passes(domain_plan(*both), *ALLOW)
        self.refused(domain_plan(*both, again(cname())), "more than one CNAME record changes", *ALLOW)
        self.refused(domain_plan(cname(), again(cname(name=HOST))), "more than one CNAME record changes", *ALLOW)
        self.refused(domain_plan(*both, again(validation("create", name="_two." + SHORT))),
                     "more than one validation record changes", *ALLOW)
        self.refused(domain_plan(*both, again(cname(name="www"))), "not the hostname's CNAME or validation record",
                     *ALLOW)

    def test_a_record_does_not_change_into_another(self):
        change = cname("update")
        change["change"]["before"] = validation()["change"]["before"]
        self.not_ours(change, "the record changes into another record")
        change["change"]["before"] = cname("no-op", name="www")["change"]["before"]
        self.not_ours(change, "not the hostname's CNAME or validation record")

    def test_the_validation_record_is_never_removed(self):
        message = "only the hostname's CNAME record may be deleted, replaced or forgotten"
        for kind in REMOVALS:
            for allow_delete in (False, True):
                for allow_domain in (False, True):
                    with self.subTest(kind=kind, allow_delete=allow_delete, allow_domain=allow_domain):
                        args = ("--allow-delete", VALIDATION) if allow_delete else ()
                        args += ALLOW if allow_domain else ()
                        out = self.refused(domain_plan(validation(kind)), VALIDATION, *args)
                        self.assertIn(message if allow_domain else "can only change with --allow-domain", out)
        # A replace that would turn it into the CNAME is still a removal of the validation record.
        change = validation("replace")
        change["change"]["after"] = cname()["change"]["after"]
        self.not_ours(change, message, "--allow-delete", VALIDATION)
        for before in (cname("no-op", name="www"), cname("no-op", zone_id="zone-other")):
            change = cname("delete")
            change["change"]["before"] = before["change"]["before"]
            self.not_ours(change, message, "--allow-delete", CNAME)

    def test_the_other_domain_resources_need_both_flags_to_be_removed(self):
        for make, address in ((cname, CNAME), (cert, CERT), (waiter, WAITER), (domain_name, NAME), (mapping, MAPPING)):
            for kind in REMOVALS:
                with self.subTest(address=address, kind=kind):
                    others = [c for c in in_place() if c["address"] != address]
                    data = domain_plan(make(kind), *others)
                    self.refused(data, "needs --allow-delete", *ALLOW)
                    self.refused(data, "can only change with --allow-domain", "--allow-delete", address)
                    self.refused(data, "needs --allow-delete")
                    self.passes(data, *ALLOW, "--allow-delete", address)

    def one_problem(self, changes, address, reason, *args):
        """The plan is refused for this and nothing else."""
        self.assertEqual(self.problems(domain_plan(*changes), *ALLOW, *args), [f"{address}: {reason}"])

    def listed(self, changes, entry):
        out = self.passes(domain_plan(*changes), *ALLOW)
        self.assertIn(entry, out.split("NOT CHECKED, read these yourself:\n")[1])

    def test_the_deprecated_value_follows_the_target_rule(self):
        for make, address, wrong in ((cname, CNAME, PROOF), (validation, VALIDATION, TARGET)):
            for value in (wrong, "203.0.113.7", MARK, ""):
                with self.subTest(address=address, value=value):
                    self.one_problem([make("create", value=value), *in_place()], address,
                                     "value is not an expected target")
            with self.subTest(address=address, value="null or absent"):
                self.passes(domain_plan(make("create", value=None), *in_place()), *ALLOW)
                change = make("create")
                del change["change"]["after"]["value"]
                self.passes(domain_plan(change, *in_place()), *ALLOW)
            with self.subTest(address=address, value="unknown"):
                self.listed([not_yet_known(make("create"), "value"), *in_place()],
                            f"{address}: value is known only after apply")
        self.one_problem([cname(value=OTHER_TARGET), *in_place()], CNAME,
                         "value is not a known target of the hostname's API domain in this plan")
        # With content unknown, an unknown value is not listed a second time.
        out = self.passes(domain_plan(*step4()), *ALLOW)
        self.assertNotIn("value is known only after apply", out)

    def test_allow_overwrite(self):
        for make, address in ((cname, CNAME), (validation, VALIDATION)):
            for label, change in [(repr(v), make("create", allow_overwrite=v)) for v in (True, MARK, "", 0)] + [
                    ("unknown", make("create", unknown={"allow_overwrite": True}))]:
                with self.subTest(address=address, case=label):
                    self.one_problem([change, *in_place()], address, "allow_overwrite must be absent, null or false")
            absent = make("create")
            del absent["change"]["after"]["allow_overwrite"]
            for change in (absent, make("create", allow_overwrite=None), make("create", allow_overwrite=False)):
                self.passes(domain_plan(change, *in_place()), *ALLOW)

    def test_a_known_cname_target_is_the_api_domains(self):
        reasons = [f"{CNAME}: {attr} is not a known target of the hostname's API domain in this plan"
                   for attr in ("content", "value")]
        stray = cname(content=OTHER_TARGET)
        self.assertEqual(self.problems(domain_plan(stray, *in_place()), *ALLOW), reasons)
        # Each of these gives the plan no target for the hostname.
        data = domain_name("read") | {"mode": "data"}
        unknown_target = new_domain_name()
        unknown_target["change"]["actions"] = ["no-op"]
        for label, others in (
                ("no API domain", []),
                ("another hostname's", [domain_name("no-op", domain_name=OTHER)]),
                ("a data source", [data]),
                ("target unknown", [unknown_target]),
                ("marked unknown", [domain_name("create", unknown={"domain_name_configuration": [
                    {"target_domain_name": True}]})]),
                ("no configuration", [domain_name("no-op", domain_name_configuration=[])])):
            with self.subTest(label):
                out = self.problems(domain_plan(cname(), cert("no-op"), *others), *ALLOW)
                self.assertEqual([line for line in out if line.startswith(CNAME)], reasons)

    def test_what_the_apply_removes_is_not_compared_with(self):
        gone = domain_plan(cname("update"), cert("no-op"), domain_name("delete"))
        self.refused(gone, f"{CNAME}: content is not a known target", *ALLOW, "--allow-delete", NAME)
        gone = domain_plan(mapping(), api("delete"))
        address = "module.service.aws_apigatewayv2_api.api"
        self.refused(gone, f"{MAPPING}: api_id is not one of our APIs", *ALLOW, "--allow-delete", address)

    def test_the_validation_records_content_is_not_changed(self):
        reason = "an update or import must not change the validation record's content"

        def update(importing=False, before=(), after=(), unknown=None, kind="update"):
            change = validation(kind, unknown=unknown)
            body = change["change"]
            body["before"], body["after"] = body["before"] | dict(before), body["after"] | dict(after)
            if importing:
                body["importing"] = {"id": MARK}
            return change

        new = {"content": OTHER_PROOF, "value": OTHER_PROOF}
        lost = not_yet_known(update(), "content", "value")
        no_old = update()
        del no_old["change"]["before"]["content"]
        for label, change in (
                ("content", update(after=new)),
                ("content alone", update(after={"content": OTHER_PROOF, "value": None})),
                ("value alone", update(after={"value": OTHER_PROOF})),
                ("old content", update(before={"content": OTHER_PROOF})),
                ("content unknown", lost),
                ("content marked unknown", update(unknown={"content": True})),
                ("no old content", no_old),
                ("imported and updated", update(importing=True, after=new)),
                ("imported unchanged but new", update(importing=True, after=new, kind="no-op")),
                ("import with no old values", update(importing=True))):
            with self.subTest(label):
                if label == "import with no old values":
                    change["change"]["actions"], change["change"]["before"] = ["create"], None
                self.one_problem([change], VALIDATION, reason)
        for label, change in (
                ("ttl only", update(after={"ttl": 60})),
                ("value dropped", update(after={"value": None})),
                ("value unknown", update(unknown={"value": True})),
                ("import", update(importing=True, kind="no-op")),
                ("import and update", update(importing=True, after={"ttl": 60}))):
            with self.subTest(label):
                self.passes(domain_plan(change), *ALLOW)

    def test_an_unknown_validation_name_needs_a_new_certificate(self):
        reason = "not the hostname's CNAME or validation record, by zone, name and type (after)"
        data = cert("create") | {"mode": "data"}
        for label, others in (("no certificate", []), ("unchanged", [cert("no-op")]), ("updated", [cert("update")]),
                              ("another hostname's", [cert(domain_name=OTHER)]), ("a data source", [data])):
            with self.subTest(label):
                out = self.problems(domain_plan(new_validation(), *others), *ALLOW)
                self.assertEqual([line for line in out if line.startswith(VALIDATION)], [f"{VALIDATION}: {reason}"])
        self.passes(domain_plan(new_validation(), cert()), *ALLOW)
        for kind in ("replace", "replace2"):
            with self.subTest(kind):
                self.passes(domain_plan(new_validation(), cert(kind)), *ALLOW, "--allow-delete", CERT)

    def test_only_one_mapping_changes(self):
        second = mapping() | {"address": MAPPING.replace("[0]", "[1]")}
        out = self.problems(domain_plan(mapping(), second, api()), *ALLOW)
        self.assertEqual(out, ["more than one API mapping changes"])
        self.passes(domain_plan(mapping(), second | {"change": mapping("no-op")["change"]}, api()), *ALLOW)

    def test_the_mapping_key_is_empty(self):
        absent = mapping()
        del absent["change"]["after"]["api_mapping_key"]
        for label, change in [(repr(v), mapping(api_mapping_key=v)) for v in ("v1", MARK, 0, False)] + [
                ("absent", absent), ("unknown", mapping(unknown={"api_mapping_key": True}))]:
            with self.subTest(label):
                self.one_problem([change, api()], MAPPING, "api_mapping_key must be known and empty")
        for key in (None, ""):
            self.passes(domain_plan(mapping(api_mapping_key=key), api()), *ALLOW)

    def test_the_mapping_is_to_our_api(self):
        reason = "api_id is not one of our APIs in this plan"
        for value in ("foreign-api-id", "", None, MARK):
            with self.subTest(value=value):
                self.one_problem([mapping(api_id=value), api()], MAPPING, reason)
        data = api("read") | {"mode": "data"}
        for label, others in [(name, [api(name=name)]) for name in FOREIGN] + [
                ("no API", []), ("a data source", [data])]:
            with self.subTest(label):
                self.one_problem([mapping(), *others], MAPPING, reason)
        # An API being created: what is marked unknown is not compared with, whatever the plan holds there.
        for attr in ("name", "id"):
            with self.subTest(unknown=attr):
                out = self.problems(domain_plan(mapping(), api("create", unknown={attr: True})), *ALLOW)
                self.assertIn(f"{MAPPING}: {reason}", out)
        self.listed([not_yet_known(mapping(), "api_id")], f"{MAPPING}: api_id is known only after apply")

    def test_the_mapping_uses_the_default_stage(self):
        for value in ("prod", "default", "", None, MARK):
            with self.subTest(value=value):
                self.one_problem([mapping(stage=value), api()], MAPPING, "stage must be $default")
        self.listed([not_yet_known(mapping(), "stage"), api()], f"{MAPPING}: stage is known only after apply")

    def test_the_api_domain_uses_the_hostnames_certificate(self):
        reason = "certificate_arn is not the hostname's certificate in this plan (after)"
        foreign = arn("acm", "certificate/foreign")

        def with_arn(value):
            return domain_name(domain_name_configuration=configuration(certificate_arn=value))

        for value in (foreign, "", None, MARK):
            with self.subTest(value=value):
                self.one_problem([with_arn(value), cert("no-op")], NAME, reason)
        for label, others in (("no certificate", []), ("another hostname's", [cert("no-op", domain_name=OTHER)])):
            with self.subTest(label):
                self.one_problem([domain_name(), *others], NAME, reason)
        entry = f"{NAME}: domain_name_configuration.certificate_arn is known only after apply"
        for unknown in ({"domain_name_configuration": [{"certificate_arn": True}]},
                        {"domain_name_configuration": True}):
            with self.subTest(unknown=unknown):
                self.listed([domain_name(unknown=unknown)], entry)
        # The certificate it moves away from is not checked.
        change = domain_name("update")
        change["change"]["before"] = domain_name("no-op", domain_name_configuration=configuration(
            certificate_arn=foreign))["change"]["before"]
        self.passes(domain_plan(change, cert("no-op")), *ALLOW)

    def test_step_2_with_the_first_service_deploy(self):
        service = [rc(rtype) for rtype in VALUES]
        for change in service:
            link = PARENTS.get(change["type"])
            if link:
                not_yet_known(change, link)
            elif change["type"] == "aws_apigatewayv2_api":
                change["change"]["after_unknown"] = {"id": True}
        out = self.passes(domain_plan(*service, *step2()), *ALLOW)
        self.assertIn(f"create: {len(VALUES) + 4}, update: 0, delete: 0, replace: 0", out)

    def test_undoing_step_4(self):
        removed = [domain_name("delete"), mapping("delete"), cname("delete")]
        data = domain_plan(cert("no-op"), waiter(), validation(), api(), *removed)
        allow = [word for change in removed for word in ("--allow-delete", change["address"])]
        self.assertIn("delete: 3", self.passes(data, *ALLOW, *allow))
        self.assertEqual(len(self.problems(data, *ALLOW)), 3)

    def test_retrying_the_certificate_waiter(self):
        rest = [cert("no-op"), validation()]
        self.passes(domain_plan(*rest, waiter("create")), *ALLOW)
        for kind in ("replace", "replace2"):
            with self.subTest(kind):
                data = domain_plan(*rest, waiter(kind))
                self.passes(data, *ALLOW, "--allow-delete", WAITER)
                self.refused(data, "needs --allow-delete", *ALLOW)

    def test_a_certificate_replacement(self):
        new = cert("replace2", unknown={"arn": True})
        new["change"]["after"] = {k: v for k, v in new["change"]["after"].items() if k != "arn"}
        pending = waiter("replace", unknown={"certificate_arn": True})
        pending["change"]["after"] = {}
        self.passes(domain_plan(new, pending), *ALLOW, "--allow-delete", CERT, "--allow-delete", WAITER)


if __name__ == "__main__":
    unittest.main()
