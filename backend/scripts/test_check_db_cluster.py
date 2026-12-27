#!/usr/bin/env python3
"""Tests for check-db-cluster.py, with a fake `aws` and no network. Every answer is invented.
python3 backend/scripts/test_check_db_cluster.py"""
import contextlib
import datetime
import importlib.util
import io
import json
import os
import pathlib
import subprocess
import sys
import unittest
from unittest import mock

CHECK = pathlib.Path(__file__).with_name("check-db-cluster.py")
sys.dont_write_bytecode = True  # no __pycache__ in the repo
spec = importlib.util.spec_from_file_location("check_db_cluster", CHECK)
tool = importlib.util.module_from_spec(spec)
spec.loader.exec_module(tool)

ACCOUNT = "0" * 12  # built, so that nothing here looks like an account id
NAME = "example-cluster"
RESOURCE_ID = "cluster-EXAMPLEID"
PREFIX = f"arn:aws:rds:eu-west-1:{ACCOUNT}:"
ARN = f"{PREFIX}cluster:{NAME}"
LOGS = f"/aws/rds/cluster/{NAME}/"
CREATED = ("--database-created", "2026-02-02")

OTHER, OTHER_ID = "MARKERother", "cluster-MARKEROTHER"
ID_ARN = f"{PREFIX}cluster:{RESOURCE_ID}"

REGION, ENCRYPTED, PROTECTED, BACKUPS, LOG_DAYS, PUBLIC, GROUPS, SNAPSHOTS, EXPORTS, LEFT, POINTS, PLANS = \
    [name for name, _ in tool.CHECKS]
TOTAL = 12


def snapshot(name="snap", kind="manual", taken="2026-03-03T10:00:00+00:00", cluster=NAME, resource=RESOURCE_ID):
    return {"DBClusterSnapshotArn": f"{PREFIX}cluster-snapshot:{name}", "DBClusterIdentifier": cluster,
            "DbClusterResourceId": resource, "SnapshotType": kind, "SnapshotCreateTime": taken}


def theirs(name="theirs", **more):
    return snapshot(name, cluster=OTHER, resource=OTHER_ID, **more)


def point(name, **more):
    """An entry AWS Backup gives for an ordinary snapshot; one of its own also has BackupVaultName."""
    return {"RecoveryPointArn": f"{PREFIX}cluster-snapshot:{name}", "Status": "COMPLETED", **more}


def retained(resource=OTHER_ID, status="retained", cluster=OTHER):
    return {"DBClusterIdentifier": cluster, "DbClusterResourceId": resource, "Status": status}


def export(source, **more):
    return {"ExportTaskIdentifier": "MARKERtask", "SourceArn": source, "Status": "COMPLETE", **more}


def rule(*ranges, v6=(), lists=(), groups=()):
    return {"IpProtocol": "tcp", "IpRanges": [{"CidrIp": r} for r in ranges],
            "Ipv6Ranges": [{"CidrIpv6": r} for r in v6], "PrefixListIds": [{"PrefixListId": p} for p in lists],
            "UserIdGroupPairs": [{"GroupId": g} for g in groups]}


def tag(key, value, prefix=""):
    return {"ConditionType": "STRINGEQUALS", "ConditionKey": prefix + key, "ConditionValue": value}


def condition(operator, key, value):
    return {operator: [{"ConditionKey": "aws:ResourceTag/" + key, "ConditionValue": value}]}


class FakeAws:
    """Answers like `aws ... --no-paginate`: it filters by the arguments it is given and refuses any it does not
    expect. Tests change the data, or replace a whole answer or its failure. Data of another cluster, which would
    fail a check, is always there."""

    # The options of each call, besides those that every call has. A tuple is a choice.
    OPTIONS = {
        "describe-db-clusters": ((), ("--db-cluster-identifier",)), "describe-db-instances": (("--filters",),),
        "describe-security-groups": (("--group-ids",),), "get-managed-prefix-list-entries": (("--prefix-list-id",),),
        "describe-log-groups": (("--log-group-name-prefix",),),
        "describe-db-cluster-snapshots": (("--snapshot-type",),), "describe-export-tasks": ((),),
        "describe-db-cluster-automated-backups": ((),),
        "list-recovery-points-by-resource": (("--resource-arn",),), "list-backup-plans": ((),),
        "list-backup-selections": (("--backup-plan-id",),),
        "get-backup-selection": (("--backup-plan-id", "--selection-id"),),
    }
    KEYS = {
        "describe-db-clusters": "DBClusters", "describe-db-instances": "DBInstances",
        "describe-security-groups": "SecurityGroups", "get-managed-prefix-list-entries": "Entries",
        "describe-log-groups": "logGroups", "describe-db-cluster-snapshots": "DBClusterSnapshots",
        "describe-db-cluster-automated-backups": "DBClusterAutomatedBackups",
        "describe-export-tasks": "ExportTasks", "list-recovery-points-by-resource": "RecoveryPoints",
        "list-backup-plans": "BackupPlansList", "list-backup-selections": "BackupSelectionsList",
    }

    def __init__(self):
        self.cluster = {
            "DBClusterArn": ARN, "DBClusterIdentifier": NAME, "DbClusterResourceId": RESOURCE_ID,
            "StorageEncrypted": True, "DeletionProtection": True, "BackupRetentionPeriod": 7,
            "DBClusterMembers": [{"DBInstanceIdentifier": "one"}, {"DBInstanceIdentifier": "two"}],
            "VpcSecurityGroups": [{"VpcSecurityGroupId": "sg-1", "Status": "active"}],
            "TagList": [{"Key": "team", "Value": "blue"}],
        }
        self.clusters = [self.cluster, {"DBClusterArn": f"{PREFIX}cluster:{OTHER}", "DBClusterIdentifier": OTHER,
                                        "DbClusterResourceId": OTHER_ID}]
        self.instances = [{"DBInstanceIdentifier": n, "PubliclyAccessible": False,
                           "VpcSecurityGroups": [{"VpcSecurityGroupId": "sg-1"}]} for n in ("one", "two")]
        self.other_instances = [{"DBInstanceIdentifier": "MARKERthree", "PubliclyAccessible": True}]
        self.groups = [{"GroupId": "sg-1", "IpPermissions": []},
                       {"GroupId": "sg-other", "IpPermissions": [rule("0.0.0.0/0")]}]
        self.prefix_lists = {"pl-1": [{"Cidr": "198.51.100.0/24"}], "pl-other": [{"Cidr": "0.0.0.0/0"}]}
        self.logs = [{"logGroupName": f"/aws/rds/cluster/{OTHER}/postgresql"}]
        self.snapshots = [snapshot("rds:auto", "automated")]
        self.shared = {"shared": [], "public": []}
        self.automated = [retained(RESOURCE_ID, "active", NAME)]
        self.exports = []
        self.points = {ARN: [point("rds:auto")], ID_ARN: [],
                       f"{PREFIX}cluster:{OTHER}": [point("x", BackupVaultName="v")]}
        self.plans = {}  # plan id: {selection id: selection}
        self.replies = {}  # operation, or operation and its last own argument: a result, or an exception to raise
        self.before = {}  # operation: run once, before it answers
        self.page_size = 100
        self.calls = []

    def select(self, *selections):
        """One backup plan with these selections, and no other plan."""
        self.plans = {"plan": {f"s{i}": s for i, s in enumerate(selections)}}

    def find(self, operation, options):
        """Everything the call asks for, or None if AWS would not know it."""
        value = next(iter(options.values()), None)
        if operation == "describe-db-clusters":
            found = [c for c in self.clusters if value in (None, c["DBClusterIdentifier"])]
            return found or None
        if operation == "describe-db-instances":
            return {f"Name=db-cluster-id,Values={NAME}": self.instances,
                    f"Name=db-cluster-id,Values={OTHER}": self.other_instances}.get(value, [])
        if operation == "describe-security-groups":
            found = [g for g in self.groups if g["GroupId"] in value]
            return found if len(found) >= len(value) else None
        if operation == "get-managed-prefix-list-entries":
            return self.prefix_lists.get(value)
        if operation == "describe-log-groups":
            return [g for g in self.logs if g["logGroupName"].startswith(value)]
        if operation == "describe-db-cluster-snapshots":
            return [s for s in self.snapshots if s["SnapshotType"] == value] + self.shared.get(value, [])
        if operation == "list-recovery-points-by-resource":
            return self.points.get(value, [])
        if operation == "list-backup-selections":
            return [{"SelectionId": i} for i in self.plans[value]] if value in self.plans else None
        return {"describe-export-tasks": self.exports, "describe-db-cluster-automated-backups": self.automated,
                "list-backup-plans": [{"BackupPlanId": p} for p in self.plans]}[operation]

    def __call__(self, args):
        self.calls.append(args)
        service, operation, *rest = args
        self.before.pop(operation, lambda: None)()
        assert rest[-5:] == ["--region", "eu-west-1", "--output", "json", "--no-paginate"], rest
        own = rest[:-5]
        for key in (operation, (operation, *own[-1:])):
            if key in self.replies:
                if isinstance(self.replies[key], Exception):
                    raise self.replies[key]
                return self.replies[key]
        token, flag = {"rds": ("Marker", "--marker"), "logs": ("nextToken", "--next-token")}.get(
            service, ("NextToken", "--next-token"))
        if own[:1] == ["--group-ids"]:
            last = next((n for n, a in enumerate(own) if a.startswith(flag)), len(own))
            options = {"--group-ids": own[1:last], **dict(a.split("=", 1) for a in own[last:])}
        else:
            options = dict(a.split("=", 1) for a in own)
        start = int(options.pop(flag, "0"))
        if tuple(options) not in self.OPTIONS[operation]:
            return 252, "", "MARKER usage"
        if operation == "get-backup-selection":
            chosen = self.plans.get(options["--backup-plan-id"], {}).get(options["--selection-id"])
            if chosen is not None:
                return 0, json.dumps({"BackupSelection": chosen}), ""
            everything = None
        else:
            everything = self.find(operation, options)
        if everything is None:
            return 254, "", "An error occurred (NotFound) when calling the X operation: MARKER"
        answer = {self.KEYS[operation]: everything[start:start + self.page_size]}
        if start + self.page_size < len(everything):
            answer[token] = str(start + self.page_size)
        return 0, json.dumps(answer), ""


class Case(unittest.TestCase):
    def setUp(self):
        self.aws = FakeAws()

    def start(self, *args, arn=ARN):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err), \
                mock.patch.dict(os.environ, {"DB_CLUSTER_ARN": arn}):
            try:
                status = tool.main(list(args), runner=self.aws)
            except SystemExit as stop:
                status = stop.code
        text = out.getvalue() + err.getvalue()
        for private in (ACCOUNT, NAME, RESOURCE_ID, "MARKER", "sg-1", "arn:aws"):
            self.assertNotIn(private, text)
        return status, text

    def passes(self, *args):
        status, text = self.start(*args)
        self.assertEqual(status, 0, text)
        self.assertIn(f"{TOTAL} of {TOTAL} checks ok\n", text)
        self.assertNotIn("FAIL", text)
        return text

    def fails(self, *checks, args=(), says=""):
        """Exactly these checks fail, and the count agrees."""
        status, text = self.start(*args)
        self.assertEqual(status, 1, text)
        failed = [line for line in text.splitlines() if line.startswith("FAIL ")]
        named = [next(name for name, _ in tool.CHECKS if line[5:].startswith(name)) for line in failed]
        self.assertEqual(named, list(checks), text)
        self.assertTrue(text.endswith(f"{TOTAL - len(checks)} of {TOTAL} checks ok\n"), text)
        self.assertIn(says, text)
        return text


class Settings(Case):
    def test_pass(self):
        text = self.passes()
        self.assertEqual(len(tool.CHECKS), TOTAL)
        self.assertEqual(text.count("ok   "), TOTAL)

    def test_argument_beats_the_environment(self):
        status, _ = self.start(ARN, arn="MARKER")
        self.assertEqual(status, 0)

    def test_only_reading_calls_in_one_region(self):
        self.aws.select({"Resources": [f"{PREFIX}cluster:other"]})
        self.aws.groups[0]["IpPermissions"] = [rule(lists=["pl-1"])]
        self.passes()
        self.assertEqual({c[1] for c in self.aws.calls}, set(self.aws.OPTIONS))
        for call in self.aws.calls:
            self.assertRegex(call[1], "^(describe|list|get)-")
            self.assertEqual(call[call.index("--region") + 1], "eu-west-1")
            self.assertIn("--no-paginate", call)
        with self.assertRaises(ValueError):
            tool.Aws(self.aws).call("rds", "delete-db-cluster")

    def test_bad_usage(self):
        tomorrow = datetime.datetime.now(datetime.timezone.utc).date() + datetime.timedelta(days=1)
        for args, arn in ([(), ""], [(), "MARKER"], [(), ARN + ":x"], [(), ARN.replace(":cluster:", ":db:")],
                          [(ARN, "MARKER"), ""], [("--MARKER",), ARN], [("--database-created", "MARKER"), ARN],
                          [("--database-created", str(tomorrow)), ARN]):
            with self.subTest(args=args, arn=arn):
                self.assertEqual(self.start(*args, arn=arn)[0], 2)
        self.assertEqual(self.aws.calls, [])

    def test_another_region_fails_everything_without_a_call(self):
        status, text = self.start(arn=ARN.replace("eu-west-1", "eu-west-2"))
        self.assertEqual((status, self.aws.calls), (1, []))
        self.assertIn(f"0 of {TOTAL} checks ok", text)

    def test_a_cluster_that_is_not_the_one_named(self):
        for change in (lambda: self.cluster(DBClusterArn=ARN.replace("eu-west-1", "eu-west-2")),
                       lambda: self.cluster(DBClusterArn=None),
                       lambda: self.aws.clusters.clear(),
                       lambda: self.aws.clusters.append(self.aws.cluster)):
            self.setUp()
            change()
            status, text = self.start()
            self.assertEqual(status, 1)
            self.assertIn(f"0 of {TOTAL} checks ok", text)

    def cluster(self, **values):
        self.aws.cluster.update(values)

    def test_cluster_settings(self):
        for name, wrong, failing in (
                ("StorageEncrypted", (False, None, "true", 1), ENCRYPTED),
                ("DeletionProtection", (False, None, "true", 1), PROTECTED),
                ("BackupRetentionPeriod", (0, 8, 35, None, "7", 7.0, True), BACKUPS)):
            for value in wrong:
                with self.subTest(name, value=value):
                    self.setUp()
                    self.cluster(**{name: value})
                    self.fails(failing)
            with self.subTest(name, value="left out"):
                self.setUp()
                del self.aws.cluster[name]
                self.fails(failing)
        self.setUp()
        self.cluster(BackupRetentionPeriod=1)
        self.passes()

    def test_pending_changes(self):
        self.cluster(PendingModifiedValues={"BackupRetentionPeriod": 5, "EngineVersion": "x"})
        self.passes()
        self.cluster(PendingModifiedValues={"BackupRetentionPeriod": 30})
        self.fails(BACKUPS, says="pending")
        self.cluster(PendingModifiedValues={"PendingCloudwatchLogsExports": {"LogTypesToEnable": ["postgresql"]}})
        self.fails(LOG_DAYS, says="pending")
        self.cluster(PendingModifiedValues=["MARKER"])
        self.fails(BACKUPS, LOG_DAYS)

    def test_logs(self):
        group = LOGS + "postgresql"
        self.cluster(EnabledCloudwatchLogsExports=["postgresql"])
        self.fails(LOG_DAYS, says="no log group")
        for days, right in ((14, True), (1, True), (15, False), (None, False), ("7", False), (0, False), (True, False)):
            with self.subTest(days=days):
                self.aws.logs = [{"logGroupName": group, "retentionInDays": days}]
                self.passes() if right else self.fails(LOG_DAYS)
        self.aws.logs = [{"logGroupName": group}]
        self.fails(LOG_DAYS, says="no retention")
        # A group with a longer name is another one, and one left from an earlier export counts too.
        self.aws.logs = [{"logGroupName": group + "2", "retentionInDays": 7}]
        self.fails(LOG_DAYS)
        self.cluster(EnabledCloudwatchLogsExports=[])
        self.passes()
        self.aws.logs = [{"logGroupName": group}]
        self.fails(LOG_DAYS)
        self.aws.logs = []
        self.cluster(EnabledCloudwatchLogsExports="MARKER")
        self.fails(LOG_DAYS)


class Network(Case):
    def test_instances(self):
        instances = self.aws.instances
        for value in (True, None, "false", 0):
            with self.subTest(value=value):
                instances[1]["PubliclyAccessible"] = value
                self.fails(PUBLIC)
        instances[1]["PubliclyAccessible"] = False
        self.aws.cluster["PubliclyAccessible"] = True
        self.fails(PUBLIC)
        self.aws.cluster["PubliclyAccessible"] = False
        self.passes()

    def test_instances_must_be_the_members(self):
        instances = self.aws.instances
        for found in (instances[:1], [], instances + [dict(instances[0], DBInstanceIdentifier="three")]):
            self.aws.instances = found
            self.fails(PUBLIC, GROUPS, says="members")
        self.aws.instances = self.aws.cluster["DBClusterMembers"] = []
        self.fails(PUBLIC, GROUPS, says="no instances")

    def rules(self, *rules):
        self.aws.groups[0]["IpPermissions"] = list(rules)

    def test_open_rules(self):
        for bad in (rule("0.0.0.0/0"), rule(v6=["::/0"]), rule("198.51.100.0/24", "0.0.0.0/0"), rule(v6=["0::0/0"]),
                    rule("0.0.0.0/1"), rule("8.0.0.0/7"),
                    rule(v6=["2000::/3"]), rule(v6=["2000::/15"]), rule(v6=["fc00::/6"]),
                    rule("MARKER"), rule(), {"IpRanges": "MARKER"}, {"IpRanges": [{}]}):
            with self.subTest(bad):
                self.rules(rule("198.51.100.0/24"), bad)
                self.fails(GROUPS)

    def test_other_rules_are_counted(self):
        self.assertIn("0 other inbound rules\n", self.passes())
        self.rules(rule("198.51.100.0/24", v6=["2001:db8::/32"]), rule(lists=["pl-1"], groups=["sg-2"]))
        self.assertIn("4 other inbound rules, for a person to read\n", self.passes())

    def test_the_widest_ranges_let_through(self):
        self.rules(rule("8.0.0.0/8", v6=["2000::/16", "fc00::/7", "fd00::/8"]))
        self.assertIn("4 other inbound rules", self.passes())

    def test_an_open_prefix_list(self):
        self.rules(rule(lists=["pl-1"]))
        self.aws.prefix_lists["pl-1"] = [{"Cidr": "198.51.100.0/24"}, {"Cidr": "0.0.0.0/1"}]
        self.fails(GROUPS)
        self.aws.page_size = 1
        self.aws.cluster["DBClusterMembers"].pop()
        self.aws.instances.pop()
        self.fails(GROUPS)

    def test_groups_must_be_those_attached(self):
        # A group on an instance only is read too.
        self.aws.instances[1]["VpcSecurityGroups"] = [{"VpcSecurityGroupId": "sg-9"}]
        self.fails(GROUPS, says="NotFound")
        self.aws.groups.append({"GroupId": "sg-9", "IpPermissions": [rule("0.0.0.0/0")]})
        self.fails(GROUPS, says="open to everyone")
        self.setUp()
        self.aws.cluster["VpcSecurityGroups"] = []
        for instance in self.aws.instances:
            instance["VpcSecurityGroups"] = []
        self.fails(GROUPS, says="no security group")


class Copies(Case):
    def snapshots(self, *snapshots):
        self.aws.snapshots = [snapshot("rds:auto", "automated"), *snapshots]

    def exports(self, *tasks):
        self.aws.exports = list(tasks)

    def test_manual_snapshots(self):
        for kind in ("manual", "awsbackup"):
            self.snapshots(snapshot(kind=kind))
            self.fails(SNAPSHOTS, says="--database-created was not given")
            self.fails(SNAPSHOTS, args=CREATED)
        self.snapshots(snapshot(cluster="old-name"))  # ours, from before a rename
        self.fails(SNAPSHOTS)
        self.snapshots(snapshot(resource=None))
        self.fails(SNAPSHOTS)
        self.snapshots(theirs(), theirs("b", kind="awsbackup"))
        self.passes()

    def test_snapshots_of_other_accounts(self):
        for kind in ("shared", "public"):
            with self.subTest(kind):
                self.setUp()
                # The same name means nothing there, but the same resource id does.
                self.aws.shared[kind] = [snapshot(resource=OTHER_ID), snapshot(resource=None)]
                self.passes()
                self.aws.shared[kind].append(snapshot("copy", cluster=OTHER))
                self.fails(SNAPSHOTS, says="1 manual")
        # Our own public one may be in two lists, and is one snapshot.
        self.snapshots(snapshot("copy", cluster=OTHER))
        self.fails(SNAPSHOTS, says="1 manual")

    def test_every_type_of_snapshot_is_asked_for(self):
        self.passes()
        self.assertEqual([c[2] for c in self.aws.calls if c[1] == "describe-db-cluster-snapshots"],
                         [f"--snapshot-type={k}" for k in ("automated", "manual", "awsbackup", "shared", "public")])
        # An answer of another type is not trusted.
        self.aws.replies = {("describe-db-cluster-snapshots", "--snapshot-type=automated"):
                            (0, json.dumps({"DBClusterSnapshots": [snapshot()]}), "")}
        self.fails(SNAPSHOTS, EXPORTS, LEFT, POINTS, says="type asked for")

    def test_database_created(self):
        old = "2026-02-01T23:59:59.999000+00:00"
        self.snapshots(snapshot(taken=old))
        self.fails(SNAPSHOTS)
        self.assertIn("1 not counted, by date", self.passes(*CREATED))
        for taken, right in (("2026-02-01T23:59:59Z", True), ("2026-02-02T00:00:00+00:00", False),
                             ("2026-02-02T00:30:00+01:00", True), ("2026-02-01T23:30:00-01:00", False),
                             ("2026-02-01T10:00:00", False), ("MARKER", False), (None, False), (1.5, False)):
            with self.subTest(taken):
                self.snapshots(snapshot(taken=taken))
                self.passes(*CREATED) if right else self.fails(SNAPSHOTS, args=CREATED)
        self.snapshots(snapshot(taken=old), snapshot("later"))
        self.fails(SNAPSHOTS, args=CREATED, says="1 manual")

    def test_exports(self):
        for source in (ARN, f"{PREFIX}cluster-snapshot:rds:auto"):
            self.exports(export(source))
            self.fails(EXPORTS, says="1 export tasks of this cluster")
        # A cluster or snapshot that is gone may have been ours under another name.
        for source in (f"{PREFIX}cluster-snapshot:gone", f"{PREFIX}cluster:gone"):
            self.exports(export(source))
            self.fails(EXPORTS, says="cannot decide: 1")
        self.exports(export("MARKER"))
        self.fails(EXPORTS)
        self.exports({})
        self.fails(EXPORTS)
        self.snapshots(theirs())
        self.exports(export(f"{PREFIX}cluster-snapshot:theirs"), export(f"{PREFIX}cluster:{OTHER}"),
                     export(f"{PREFIX}snapshot:x"))
        self.passes()
        self.aws.clusters[1]["DbClusterResourceId"] = RESOURCE_ID  # renamed while this runs
        self.fails(EXPORTS, says="1 export tasks of this cluster")
        del self.aws.clusters[1]["DbClusterResourceId"]
        self.fails(EXPORTS, says="unexpected answer")

    def test_exports_from_before_the_date(self):
        for source in (ARN, f"{PREFIX}cluster-snapshot:rds:auto", f"{PREFIX}cluster-snapshot:gone",
                       f"{PREFIX}cluster:gone"):
            for name in ("SnapshotTime", "TaskEndTime"):
                with self.subTest(source, time=name):
                    self.exports(export(source, **{name: "2026-01-01T00:00:00Z"}))
                    self.fails(EXPORTS)
                    self.assertIn("1 not counted, by date", self.passes(*CREATED))
                    self.exports(export(source, **{name: "2026-02-02T00:00:00Z"}))
                    self.fails(EXPORTS, args=CREATED)
            self.exports(export(source, SnapshotTime="2026-02-02T00:00:00Z", TaskEndTime="2026-01-01T00:00:00Z"))
            self.fails(EXPORTS, args=CREATED)

    def test_leftovers_are_counted(self):
        self.assertIn("0 manual snapshots of other clusters, 0 retained automated backups of deleted clusters\n",
                      self.passes())
        self.snapshots(theirs(), theirs("b", taken=None), theirs("c", taken="2026-02-01T00:00:00Z"))
        self.aws.automated += [retained(), retained(cluster=NAME), retained(status="active"),
                               retained(status="creating")]
        says = " manual snapshots of other clusters, 2 retained automated backups of deleted clusters, for a person"
        self.assertIn("3" + says, self.passes())
        self.assertIn("2" + says, self.passes(*CREATED))
        self.snapshots(theirs(taken="MARKER"))
        self.fails(LEFT)

    def test_a_retained_backup_of_this_cluster(self):
        for wrong, says in ((retained(RESOURCE_ID), "1 retained"), (retained(None), "unexpected"),
                            (retained(status="MARKER"), "unexpected"), ({}, "unexpected")):
            with self.subTest(wrong):
                self.aws.automated = [retained(), wrong]
                self.fails(LEFT, args=CREATED, says=says)


class RecoveryPoints(Case):
    def lists_read(self):
        return sum(c[1:3] == ["list-recovery-points-by-resource", f"--resource-arn={ARN}"] for c in self.aws.calls)

    def test_ordinary_snapshots_are_left_to_the_snapshot_check(self):
        for arn in (ARN, ID_ARN):
            with self.subTest(arn):
                self.setUp()
                self.aws.snapshots.append(snapshot("old", taken="2026-01-01T00:00:00Z"))
                self.aws.points[arn] = [point("rds:auto"), point("old")]
                self.passes(*CREATED)
                self.assertEqual(self.lists_read(), 1)
                self.fails(SNAPSHOTS)

    def test_everything_else_fails(self):
        self.aws.snapshots += [theirs(), snapshot("awsbackup:odd", "automated"), snapshot("awsbackup:x", "awsbackup")]
        self.aws.shared["shared"] = [snapshot("shared", cluster=OTHER, taken="2026-01-01T00:00:00Z")]
        for arn in (ARN, ID_ARN):
            for wrong in (point("rds:auto", BackupVaultName="MARKER"), point("rds:auto", BackupVaultName=None),
                          point("rds:gone"), point("gone"), point("theirs"), point("shared"), point("awsbackup:odd"),
                          point("awsbackup:x"), point("awsbackup:gone"), {"RecoveryPointArn": "MARKER"}, {}):
                with self.subTest(arn, wrong=wrong):
                    self.aws.points = {ARN: [point("rds:auto")], ID_ARN: []}
                    self.aws.points[arn] = self.aws.points[arn] + [wrong]
                    # The awsbackup snapshot also fails its own check.
                    self.fails(SNAPSHOTS, POINTS, args=CREATED)
        self.assertEqual(self.lists_read() % 2, 0)

    def test_a_snapshot_that_comes_or_goes_between_the_lists(self):
        def comes(new):
            def change():
                self.aws.snapshots.append(new)
                self.aws.points[ARN].append(point(new["DBClusterSnapshotArn"].split(":cluster-snapshot:")[1]))
            self.aws.before["list-recovery-points-by-resource"] = change

        comes(snapshot("rds:new", "automated"))
        self.passes()
        self.assertEqual(self.lists_read(), 2)
        # A new manual one was not there for the snapshot check, so it is judged here.
        self.setUp()
        comes(snapshot("new"))
        self.fails(POINTS, args=CREATED, says="1 manual snapshots")
        self.setUp()
        self.aws.points[ARN].append(point("rds:gone"))
        real = self.aws.find

        def expires(operation, options):
            found = real(operation, options)
            if operation == "list-recovery-points-by-resource" and options["--resource-arn"] == ID_ARN:
                self.aws.points[ARN] = [point("rds:auto")]
            return found
        self.aws.find = expires
        self.passes()
        self.assertEqual(self.lists_read(), 2)

    def test_the_resource_id_form_may_be_unknown_to_aws_backup(self):
        def refuse(arn, code):
            error = f"An error occurred ({code}) when calling the X operation: MARKER"
            self.aws.replies = {("list-recovery-points-by-resource", f"--resource-arn={arn}"): (254, "", error)}

        for code in ("InvalidParameterValueException", "ResourceNotFoundException", "ValidationException"):
            refuse(ID_ARN, code)
            self.passes()
            refuse(ARN, code)
            self.fails(POINTS, says=code)
        for code in ("AccessDeniedException", "ThrottlingException", "ServiceUnavailableException"):
            refuse(ID_ARN, code)
            self.fails(POINTS, says=code)
        # Refused on a later page, it is not known to hold none.
        refuse(ID_ARN, "InvalidParameterValueException")
        refusal, = self.aws.replies.values()
        self.aws.replies = {("list-recovery-points-by-resource", "--next-token=1"): refusal}
        self.aws.page_size = 1
        self.aws.points[ID_ARN] = [point("rds:auto")] * 2
        self.fails(POINTS)


class BackupPlans(Case):
    def test_selections(self):
        blue = condition("StringEquals", "team", "blue")
        red = condition("StringEquals", "team", "red")
        covers, unsure = "1 of 1 backup selections cover", "cannot decide"
        for selection, says in (
                # Resources.
                ({"Resources": [ARN]}, covers),
                ({"Resources": ["*"]}, covers),
                ({"Resources": [f"{PREFIX}cluster:*"]}, covers),
                ({"Resources": ["arn:aws:rds:*:*:cluster:example-*"]}, covers),
                ({"Resources": [f"{PREFIX}cluster:{RESOURCE_ID}"]}, unsure),
                ({"Resources": ["arn:aws:rds:*:*:cluster:cluster-*"]}, unsure),
                ({"Resources": [ARN.upper()]}, unsure),
                ({"Resources": ["arn:aws:rds:?"]}, unsure),
                ({"Resources": [f"{PREFIX}cluster:other", "arn:aws:dynamodb:*:*:table/*"]}, None),
                ({"Resources": [ARN + "-2"]}, None),
                ({"Resources": ["*"], "NotResources": [ARN]}, None),
                ({"Resources": ["*"], "NotResources": ["arn:aws:rds:*"]}, None),
                ({"Resources": ["*"], "NotResources": [f"{PREFIX}cluster:other"]}, covers),
                ({"Resources": ["*"], "NotResources": [ARN.upper()]}, unsure),
                # Tags in ListOfTags: any one is enough, and it adds to Resources.
                ({"ListOfTags": [tag("team", "red"), tag("team", "blue")]}, covers),
                ({"ListOfTags": [tag("team", "blue", "aws:ResourceTag/")]}, covers),
                ({"ListOfTags": [tag("team", "red"), tag("other", "blue")]}, None),
                ({"ListOfTags": [tag("Team", "Blue")]}, unsure),
                ({"ListOfTags": [tag("team", "b*")]}, unsure),
                ({"ListOfTags": [dict(tag("team", "red"), ConditionType="NEW")]}, unsure),
                ({"Resources": [f"{PREFIX}cluster:other"], "ListOfTags": [tag("team", "blue")]}, covers),
                ({"Resources": ["*"], "ListOfTags": [tag("team", "red")]}, covers),
                ({"NotResources": [ARN], "ListOfTags": [tag("team", "blue")]}, covers),
                # Conditions: every one must hold, and they narrow Resources.
                ({"Resources": ["*"], "Conditions": blue}, covers),
                ({"Resources": ["*"], "Conditions": red}, None),
                ({"Resources": ["*"], "Conditions": {**blue, **condition("StringLike", "team", "r*")}}, None),
                ({"Resources": ["*"], "Conditions": condition("StringLike", "team", "b*")}, covers),
                ({"Resources": ["*"], "Conditions": condition("StringNotEquals", "team", "blue")}, None),
                ({"Resources": ["*"], "Conditions": condition("StringNotEquals", "team", "red")}, covers),
                ({"Resources": ["*"], "Conditions": condition("StringNotLike", "team", "b*")}, None),
                ({"Resources": ["*"], "Conditions": condition("StringNotLike", "absent", "b*")}, covers),
                ({"Resources": ["*"], "Conditions": condition("StringEquals", "team", "Blue")}, unsure),
                ({"Resources": ["*"], "Conditions": condition("StringNew", "team", "red")}, unsure),
                ({"Resources": ["*"], "Conditions": {"StringEquals": [tag("team", "red")]}}, unsure),
                ({"Resources": ["*"], "Conditions": {"StringEquals": [], "StringLike": None}}, covers),
                ({"Conditions": blue}, unsure),
                ({"Conditions": red}, None),
                ({"Conditions": blue, "ListOfTags": [tag("team", "red")]}, unsure),
                ({"Conditions": red, "ListOfTags": [tag("team", "blue")]}, covers),
                # Nothing, or something new.
                ({}, unsure),
                ({"Resources": [], "ListOfTags": [], "Conditions": {}}, unsure),
                ({"Resources": [f"{PREFIX}cluster:other"], "Added": 1}, unsure),
                ({"Resources": "*"}, "unexpected answer"),
                ({"Resources": [1]}, "unexpected answer"),
                ({"ListOfTags": [{"ConditionType": "STRINGEQUALS"}]}, "unexpected answer"),
                ({"Conditions": ["x"]}, "unexpected answer"),
                ({"Resources": ["*"], "Conditions": {"StringEquals": "x"}}, "unexpected answer")):
            with self.subTest(selection):
                self.aws.select({"SelectionName": "MARKER", "IamRoleArn": "MARKER", **selection})
                self.passes() if says is None else self.fails(PLANS, says=says)

    def test_tags_that_cannot_be_read(self):
        del self.aws.cluster["TagList"]
        self.passes()
        self.aws.select({"ListOfTags": [tag("team", "red")]})
        self.fails(PLANS)

    def test_one_of_several(self):
        self.aws.select({"Resources": [f"{PREFIX}cluster:other"]}, {"Resources": [ARN]}, {"Resources": ["?"]})
        self.fails(PLANS, says="1 of 3 backup selections cover")


class Calls(Case):
    # Each call, and the checks that rest on it.
    NEEDED = {
        "describe-db-clusters": [name for name, _ in tool.CHECKS],
        "describe-db-instances": [PUBLIC, GROUPS],
        "describe-security-groups": [GROUPS],
        "get-managed-prefix-list-entries": [GROUPS],
        "describe-log-groups": [LOG_DAYS],
        "describe-db-cluster-snapshots": [SNAPSHOTS, EXPORTS, LEFT, POINTS],
        "describe-export-tasks": [EXPORTS],
        "describe-db-cluster-automated-backups": [LEFT],
        "list-recovery-points-by-resource": [POINTS],
        "list-backup-plans": [PLANS],
        "list-backup-selections": [PLANS],
        "get-backup-selection": [PLANS],
    }

    def setUp(self):
        super().setUp()
        self.aws.select({"Resources": [f"{PREFIX}cluster:other"]})
        self.aws.groups[0]["IpPermissions"] = [rule(lists=["pl-1"])]
        self.passes()

    def test_the_exact_calls(self):
        self.assertEqual([c[1:-5] for c in self.aws.calls], [
            ["describe-db-clusters", f"--db-cluster-identifier={NAME}"],
            ["describe-log-groups", f"--log-group-name-prefix={LOGS}"],
            ["describe-db-instances", f"--filters=Name=db-cluster-id,Values={NAME}"],
            ["describe-security-groups", "--group-ids", "sg-1"],
            ["get-managed-prefix-list-entries", "--prefix-list-id=pl-1"],
            *(["describe-db-cluster-snapshots", f"--snapshot-type={k}"]
              for k in ("automated", "manual", "awsbackup", "shared", "public")),
            ["describe-db-clusters"], ["describe-export-tasks"], ["describe-db-cluster-automated-backups"],
            ["list-recovery-points-by-resource", f"--resource-arn={ARN}"],
            ["list-recovery-points-by-resource", f"--resource-arn={ID_ARN}"],
            ["list-backup-plans"], ["list-backup-selections", "--backup-plan-id=plan"],
            ["get-backup-selection", "--backup-plan-id=plan", "--selection-id=s0"]])

    def test_every_call_that_goes_wrong(self):
        self.assertEqual({c[1] for c in self.aws.calls}, set(self.NEEDED))
        denied = f"\nAn error occurred (AccessDenied) when calling the X operation: MARKER {ARN} is not authorized\n"
        for operation, checks in self.NEEDED.items():
            key = self.aws.KEYS.get(operation, "BackupSelection")
            for reply, says in (
                    ((254, "", denied), "failed (AccessDenied)"),
                    ((255, "", f"MARKER {ARN}"), "no error code"),
                    ((1, '{"' + key + '": []}', ""), "failed"),
                    ((0, "", ""), "no JSON object"),
                    ((0, "MARKER{", ""), "no JSON object"),
                    ((0, "[]", ""), "no JSON object"),
                    ((0, "{}", ""), "unexpected answer"),
                    ((0, json.dumps({key: "MARKER"}), ""), "unexpected answer"),
                    ((0, json.dumps({key: ["MARKER"]}), ""), "unexpected answer"),
                    (FileNotFoundError("MARKER"), "could not run (FileNotFoundError)"),
                    (subprocess.TimeoutExpired(["aws", ARN], 1), "could not run (TimeoutExpired)"),
                    (RuntimeError("MARKER"), "could not be checked (RuntimeError)")):
                with self.subTest(operation, says=says):
                    self.aws.replies = {operation: reply}
                    self.fails(*checks, says=says)

    def test_one_type_of_snapshot_denied(self):
        for kind in ("automated", "manual", "awsbackup", "shared", "public"):
            self.aws.replies = {("describe-db-cluster-snapshots", f"--snapshot-type={kind}"): (254, "", "")}
            self.fails(*self.NEEDED["describe-db-cluster-snapshots"])

    def test_pages(self):
        """What makes a check fail is on the last page of each list."""
        group = {"logGroupName": LOGS + "a", "retentionInDays": 7}
        for name, change, checks in (
                ("clusters", lambda a: a.clusters.append(a.cluster), self.NEEDED["describe-db-clusters"]),
                ("instances", lambda a: a.instances.append({"DBInstanceIdentifier": "x"}), [PUBLIC, GROUPS]),
                ("groups", lambda a: a.groups.append({"GroupId": "sg-1", "IpPermissions": []}), [GROUPS]),
                ("prefix list", lambda a: a.prefix_lists["pl-1"].append({"Cidr": "::/0"}), [GROUPS]),
                ("logs", lambda a: a.logs.extend([group, group, {"logGroupName": LOGS + "b"}]), [LOG_DAYS]),
                ("snapshots", lambda a: a.snapshots.extend([theirs(), theirs("b"), snapshot()]), [SNAPSHOTS]),
                ("exports", lambda a: a.exports.extend([export(f"{PREFIX}cluster:{OTHER}")] * 2 + [export(ARN)]),
                 [EXPORTS]),
                ("automated", lambda a: a.automated.extend([retained(), retained(RESOURCE_ID)]), [LEFT]),
                ("points", lambda a: a.points[ARN].extend([point("rds:auto"), point("gone")]), [POINTS]),
                ("points, by id", lambda a: a.points[ID_ARN].extend([point("rds:auto"), point("gone")]), [POINTS]),
                ("selections", lambda a: a.plans["plan"].update(bad={"Resources": [ARN]}), [PLANS]),
                ("plans", lambda a: a.plans.update(two={}, bad={"s0": {"Resources": [ARN]}}), [PLANS])):
            with self.subTest(name):
                self.setUp()
                self.aws.page_size = 1
                self.passes()
                change(self.aws)
                self.fails(*checks)

    def test_bad_page_tokens(self):
        for token in ("same", 5, ["MARKER"]):
            with self.subTest(token):
                answer = json.dumps({"BackupPlansList": [], "NextToken": token})
                self.aws.replies = {"list-backup-plans": (0, answer, "")}
                self.fails(PLANS, says="page token")
        numbers = iter(range(10**6))
        self.aws.replies = {}
        real = self.aws.__call__

        def endless(args):
            if args[1] != "list-backup-plans":
                return real(args)
            return 0, json.dumps({"BackupPlansList": [], "NextToken": str(next(numbers))}), ""
        self.aws, keep = endless, self.aws
        self.fails(PLANS, says="too many pages")
        self.aws = keep

    def test_the_real_runner(self):
        done = subprocess.CompletedProcess([], 3, "out", "err")
        with mock.patch.object(tool.subprocess, "run", return_value=done) as run:
            self.assertEqual(tool.run_aws(["rds", "describe-x"]), (3, "out", "err"))
        self.assertEqual(run.call_args.args, (["aws", "rds", "describe-x"],))
        self.assertEqual(run.call_args.kwargs["stdin"], subprocess.DEVNULL)
        self.assertTrue(run.call_args.kwargs["timeout"])


if __name__ == "__main__":
    unittest.main()
