#!/usr/bin/env python3
"""Check that the database cluster is set up as the service needs. It only reads, through the `aws` CLI.

Usage: check-db-cluster.py [--database-created YYYY-MM-DD] [CLUSTER_ARN]

CLUSTER_ARN defaults to DB_CLUSTER_ARN in the environment. Credentials are those of the `aws` CLI.
--database-created is the UTC date of step 2 of "First deployment" in infra/README.md. Manual snapshots and exports
from before that day are not counted against the cluster.
Every check must be proven: a call that fails, is denied or answers in an unexpected way is a FAIL.
It looks in eu-west-1 and in this account only: copies elsewhere are for a person to look for.
Exit 0 all proven, 1 something is not, 2 usage. Prints counts and settings, never an ARN, name or account id.
"""
import argparse
import datetime
import ipaddress
import json
import os
import re
import subprocess
import sys

REGION = "eu-west-1"
MAX_BACKUP_DAYS = 7
MAX_LOG_DAYS = 14
MAX_PAGES = 1000
CALL_SECONDS = 120
CLUSTER_ARN = re.compile(r"arn:aws:rds:([a-z0-9-]+):([0-9]{12}):cluster:([a-z][a-z0-9-]{0,62})")
EXPORT_SOURCE = re.compile(r"arn:aws:rds:[a-z0-9-]+:[0-9]{12}:(cluster|cluster-snapshot|db|snapshot):.+")
# What AWS Backup answers when it takes an ARN for no resource of its own.
NO_SUCH_RESOURCE = {"InvalidParameterValueException", "ResourceNotFoundException", "ValidationException"}
OWN_SNAPSHOTS, OTHERS_SNAPSHOTS = ("automated", "manual", "awsbackup"), ("shared", "public")
# Private IPv6 space. The private IPv4 ranges need no such exception: none is wider than the limit.
PRIVATE_V6 = ipaddress.ip_network("fc00::/7")
WIDEST = {4: 8, 6: 16}  # the shortest prefix that an inbound rule may have outside private space
TAG_PREFIX = "aws:ResourceTag/"


class Unproven(Exception):
    """A check that is false or cannot be decided. Its text is fixed or a count, so it may be printed."""


class Failed(Unproven):
    """A call that AWS refused, with its error code if there was one."""

    def __init__(self, message, code):
        super().__init__(message)
        self.code = code


def require(condition, message):
    if not condition:
        raise Unproven(message)


def run_aws(args):
    """Run the CLI once and return (status, stdout, stderr)."""
    env = {**os.environ, "AWS_PAGER": "", "AWS_CLI_AUTO_PROMPT": "off"}
    done = subprocess.run(["aws", *args], stdin=subprocess.DEVNULL, capture_output=True, text=True, env=env,
                          timeout=CALL_SECONDS)
    return done.returncode, done.stdout, done.stderr


def field(item, name, kind, what):
    """Return item[name], which must be of exactly this type (so True is not a number)."""
    value = item.get(name) if isinstance(item, dict) else None
    require(type(value) is kind, f"unexpected answer: {what} has no usable {name}")
    return value


def items(item, name, what):
    """Return a list of objects that may be left out when empty."""
    value = item.get(name)
    require(value is None or isinstance(value, list) and all(isinstance(v, dict) for v in value),
            f"unexpected answer: {what} has no usable {name}")
    return value or []


def moment(item, name, what):
    text = field(item, name, str, what)
    try:
        value = datetime.datetime.fromisoformat(text.replace("Z", "+00:00"))
    except ValueError:
        value = None
    require(value is not None and value.tzinfo is not None, f"unexpected answer: {what} has no usable {name}")
    return value


class Aws:
    def __init__(self, runner):
        self.runner = runner

    def call(self, service, operation, *args):
        # The guard that keeps this script read-only.
        if not operation.startswith(("describe-", "list-", "get-")):
            raise ValueError("only describe, list and get calls are allowed")
        command = [service, operation, *args, "--region", REGION, "--output", "json", "--no-paginate"]
        try:
            status, out, err = self.runner(command)
        except (OSError, subprocess.SubprocessError, UnicodeError) as error:
            raise Unproven(f"{service} {operation} could not run ({type(error).__name__})") from None
        if status != 0:
            # The CLI's message can hold ARNs, so only its error code is shown.
            code = re.search(r"An error occurred \(([A-Za-z.]{1,80})\)", err)
            code = code[1] if code else None
            raise Failed(f"{service} {operation} failed ({code or 'no error code'})", code)
        try:
            answer = json.loads(out)
        except (ValueError, RecursionError):
            answer = None
        require(isinstance(answer, dict), f"unexpected answer: {service} {operation} gave no JSON object")
        return answer

    def pages(self, service, operation, key, *args, token="NextToken", flag="--next-token", empty_on=()):
        """Return the objects under key from every page. An error code in empty_on means there are none."""
        found, seen, more = [], set(), []
        for _ in range(MAX_PAGES):
            try:
                answer = self.call(service, operation, *args, *more)
            except Failed as error:
                if error.code in empty_on and not more:
                    return []
                raise
            page = answer.get(key)
            require(isinstance(page, list) and all(isinstance(i, dict) for i in page),
                    f"unexpected answer: {service} {operation} has no usable {key}")
            found += page
            following = answer.get(token)
            if following is None or following == "":
                return found
            require(isinstance(following, str) and following not in seen,
                    f"unexpected answer: {service} {operation} has a bad or repeated page token")
            seen.add(following)
            more = [f"{flag}={following}"]
        raise Unproven(f"{service} {operation} has too many pages")

    def rds(self, operation, key, *args):
        return self.pages("rds", operation, key, *args, token="Marker", flag="--marker")


def wildcard(pattern, text):
    """Whether an AWS Backup pattern, in which * is any text, matches."""
    return re.fullmatch(".*".join(map(re.escape, pattern.split("*"))), text, re.DOTALL) is not None


class Cluster:
    """The checks of one cluster. Each returns a detail to print, or raises Unproven."""

    def __init__(self, aws, arn, created):
        self.aws, self.arn, self.created = aws, arn, created
        self.region, self.account, self.name = CLUSTER_ARN.fullmatch(arn).groups()
        self.answers = {}

    def once(self, name, read):
        """Read something several checks need once; a failure is kept and fails each of them."""
        if name not in self.answers:
            try:
                self.answers[name] = read()
            except Unproven as error:
                self.answers[name] = error
        if isinstance(self.answers[name], Unproven):
            raise self.answers[name]
        return self.answers[name]

    @property
    def cluster(self):
        def read():
            require(self.region == REGION, f"the ARN is not in {REGION}, so nothing was read")
            found = self.aws.rds("describe-db-clusters", "DBClusters", f"--db-cluster-identifier={self.name}")
            require(len(found) == 1 and found[0].get("DBClusterArn") == self.arn,
                    "the cluster found is not the one in the ARN")
            return found[0]
        return self.once("cluster", read)

    @property
    def instances(self):
        def read():
            members = {field(m, "DBInstanceIdentifier", str, "a member")
                       for m in field(self.cluster, "DBClusterMembers", list, "the cluster")}
            found = self.aws.rds("describe-db-instances", "DBInstances",
                                 f"--filters=Name=db-cluster-id,Values={self.name}")
            names = [field(i, "DBInstanceIdentifier", str, "an instance") for i in found]
            require(members, "the cluster has no instances to check")
            require(len(names) == len(members) and set(names) == members,
                    "the instances found are not the cluster's members")
            return found
        return self.once("instances", read)

    @property
    def snapshots(self):
        return self.once("snapshots", self.list_snapshots)

    def list_snapshots(self):
        """Every cluster snapshot that this account can see, by type."""
        found = {}
        for kind in OWN_SNAPSHOTS + OTHERS_SNAPSHOTS:
            found[kind] = self.aws.rds("describe-db-cluster-snapshots", "DBClusterSnapshots", f"--snapshot-type={kind}")
            require(kind in OTHERS_SNAPSHOTS or all(s.get("SnapshotType") == kind for s in found[kind]),
                    "unexpected answer: a snapshot is not of the type asked for")
        return found

    @property
    def resource_id(self):
        return field(self.cluster, "DbClusterResourceId", str, "the cluster")

    def is_ours(self, snapshot, kind):
        """Ours by resource id, which a rename keeps, or by name, which means nothing in another account."""
        name = field(snapshot, "DBClusterIdentifier", str, "a snapshot")
        return snapshot.get("DbClusterResourceId") == self.resource_id or name == self.name and kind in OWN_SNAPSHOTS

    def before_date(self, taken):
        return self.created is not None and taken.astimezone(datetime.timezone.utc).date() < self.created

    def in_region(self):
        self.cluster
        return ""

    def encrypted(self):
        require(field(self.cluster, "StorageEncrypted", bool, "the cluster"), "storage is not encrypted")
        return ""

    def protected(self):
        require(field(self.cluster, "DeletionProtection", bool, "the cluster"), "deletion protection is off")
        return ""

    def pending(self):
        value = self.cluster.get("PendingModifiedValues")
        require(value is None or isinstance(value, dict),
                "unexpected answer: the cluster has no usable PendingModifiedValues")
        return value or {}

    def backup_retention(self):
        days = field(self.cluster, "BackupRetentionPeriod", int, "the cluster")
        require(1 <= days <= MAX_BACKUP_DAYS, f"backups are kept for {days} days")
        if self.pending().get("BackupRetentionPeriod") is not None:
            later = field(self.pending(), "BackupRetentionPeriod", int, "the pending change")
            require(1 <= later <= MAX_BACKUP_DAYS, f"a pending change keeps backups for {later} days")
        return f"{days} days"

    def log_retention(self):
        kinds = self.cluster.get("EnabledCloudwatchLogsExports")
        require(kinds is None or isinstance(kinds, list) and all(isinstance(k, str) for k in kinds),
                "unexpected answer: the cluster has no usable EnabledCloudwatchLogsExports")
        require(not self.pending().get("PendingCloudwatchLogsExports"), "a change of the exported logs is pending")
        # Groups are read even with no export on, because one left from an earlier export still holds logs.
        prefix = f"/aws/rds/cluster/{self.name}/"
        groups = self.aws.pages("logs", "describe-log-groups", "logGroups", f"--log-group-name-prefix={prefix}",
                                token="nextToken")
        names = [field(g, "logGroupName", str, "a log group") for g in groups]
        require(all(n.startswith(prefix) for n in names), "unexpected answer: a log group of something else")
        missing = {prefix + kind for kind in kinds or []} - set(names)
        require(not missing, f"{len(missing)} exported logs have no log group to check")
        endless = sum(g.get("retentionInDays") is None for g in groups)
        require(not endless, f"{endless} log groups have no retention set")
        days = [field(g, "retentionInDays", int, "a log group") for g in groups]
        long = sum(not 1 <= d <= MAX_LOG_DAYS for d in days)
        require(not long, f"{long} log groups are kept more than {MAX_LOG_DAYS} days")
        return f"{len(groups)} log groups"

    def not_public(self):
        public = sum(field(i, "PubliclyAccessible", bool, "an instance") for i in self.instances)
        require(not public, f"{public} instances are publicly accessible")
        require(self.cluster.get("PubliclyAccessible") in (None, False), "the cluster is publicly accessible")
        return f"{len(self.instances)} instances"

    def security_groups(self):
        wanted = set()
        for owner in [self.cluster, *self.instances]:
            attached = field(owner, "VpcSecurityGroups", list, "the cluster or an instance")
            wanted |= {field(g, "VpcSecurityGroupId", str, "a security group") for g in attached}
        require(wanted, "no security group was found")
        groups = self.aws.pages("ec2", "describe-security-groups", "SecurityGroups", "--group-ids", *sorted(wanted))
        names = [field(g, "GroupId", str, "a security group") for g in groups]
        require(len(names) == len(wanted) and set(names) == wanted, "the security groups found are not those attached")

        rules = wide = 0
        lists = {}
        for group in groups:
            for permission in field(group, "IpPermissions", list, "a security group"):
                require(isinstance(permission, dict), "unexpected answer: an inbound rule is not an object")
                ranges = [field(r, "CidrIp", str, "a rule") for r in items(permission, "IpRanges", "a rule")]
                ranges += [field(r, "CidrIpv6", str, "a rule") for r in items(permission, "Ipv6Ranges", "a rule")]
                prefix_lists = [field(p, "PrefixListId", str, "a rule")
                                for p in items(permission, "PrefixListIds", "a rule")]
                sources = len(ranges) + len(prefix_lists) + len(items(permission, "UserIdGroupPairs", "a rule"))
                require(sources, "unexpected answer: an inbound rule has no source")
                rules += sources
                wide += sum(map(too_wide, ranges))
                for name in prefix_lists:
                    if name not in lists:
                        entries = self.aws.pages("ec2", "get-managed-prefix-list-entries", "Entries",
                                                 f"--prefix-list-id={name}")
                        lists[name] = any(too_wide(field(e, "Cidr", str, "a prefix list")) for e in entries)
                    wide += lists[name]
        require(not wide, f"{wide} inbound rules are open to everyone or to a very wide range")
        return f"{rules} other inbound rules" + (", for a person to read" if rules else "")

    def no_snapshots(self):
        self.cluster
        return self.judge(self.snapshots)

    def judge(self, snapshots):
        old = new = 0
        seen = set()
        for kind, found in snapshots.items():
            for snapshot in found:
                # An automated one ends with the backup retention, and cannot be shared.
                if not self.is_ours(snapshot, kind) or kind == "automated":
                    continue
                arn = field(snapshot, "DBClusterSnapshotArn", str, "a snapshot")
                if arn in seen:  # a public one may be listed twice
                    continue
                seen.add(arn)
                if self.before_date(moment(snapshot, "SnapshotCreateTime", "a snapshot")):
                    old += 1
                else:
                    new += 1
        hint = "" if self.created else "; --database-created was not given"
        require(not new, f"{new} manual snapshots of this cluster{hint}")
        return f"{old} not counted, by date"

    def leftovers(self):
        """What a restored copy may have left. Only a person can tell whether it came from this cluster."""
        self.cluster
        others = 0
        for snapshot in self.snapshots["manual"]:
            if self.is_ours(snapshot, "manual"):
                continue
            # One still being made has no time yet.
            old = snapshot.get("SnapshotCreateTime") is not None \
                and self.before_date(moment(snapshot, "SnapshotCreateTime", "a snapshot"))
            others += not old
        retained = ours = 0
        for backup in self.aws.rds("describe-db-cluster-automated-backups", "DBClusterAutomatedBackups"):
            status = field(backup, "Status", str, "an automated backup")
            require(status in ("active", "creating", "retained"),
                    "unexpected answer: an automated backup has an unknown status")
            if status == "retained":
                retained += 1
                ours += field(backup, "DbClusterResourceId", str, "an automated backup") == self.resource_id
        require(not ours, f"{ours} retained automated backups are of this cluster")
        counts = (f"{others} manual snapshots of other clusters, "
                  f"{retained} retained automated backups of deleted clusters")
        return counts + (", for a person to read" if others + retained else "")

    def no_exports(self):
        self.cluster
        known = {field(s, "DBClusterSnapshotArn", str, "a snapshot"): self.is_ours(s, kind)
                 for kind, found in self.snapshots.items() for s in found}
        # Clusters that exist now: an export of one with another resource id is not of ours.
        for other in self.aws.rds("describe-db-clusters", "DBClusters"):
            identity = field(other, "DbClusterResourceId", str, "a cluster")
            known[field(other, "DBClusterArn", str, "a cluster")] = identity == self.resource_id
        known[self.arn] = True
        ours = unsure = old = 0
        for task in self.aws.rds("describe-export-tasks", "ExportTasks"):
            source = field(task, "SourceArn", str, "an export task")
            kind = EXPORT_SOURCE.fullmatch(source)
            require(kind, "unexpected answer: an export task has an unknown source")
            if known.get(source) is False or kind[1] in ("db", "snapshot"):
                continue
            # Without the time of its data, an export holds nothing newer than its own end.
            when = "SnapshotTime" if task.get("SnapshotTime") is not None else "TaskEndTime"
            if task.get(when) is not None and self.before_date(moment(task, when, "an export task")):
                old += 1
            elif source in known:
                ours += 1
            else:
                unsure += 1
        require(not ours, f"{ours} export tasks of this cluster or its snapshots")
        require(not unsure, f"cannot decide: {unsure} export tasks are of clusters or snapshots that no longer exist")
        return f"{old} not counted, by date"

    def no_recovery_points(self):
        def unexplained(snapshots):
            """The recovery points that are not ordinary snapshots which the snapshot check has judged."""
            judged = {field(s, "DBClusterSnapshotArn", str, "a snapshot")
                      for kind in ("automated", "manual") for s in snapshots[kind] if self.is_ours(s, kind)}
            left = set()
            for arn, empty_on in ((self.arn, ()), (self.id_arn, NO_SUCH_RESOURCE)):
                for point in self.aws.pages("backup", "list-recovery-points-by-resource", "RecoveryPoints",
                                            f"--resource-arn={arn}", empty_on=empty_on):
                    name = field(point, "RecoveryPointArn", str, "a recovery point")
                    if "BackupVaultName" in point or name not in judged or ":cluster-snapshot:awsbackup:" in name:
                        left.add(name)
            return left

        self.cluster
        if unexplained(self.snapshots):
            # A snapshot may have come or gone between the two lists, so read both again, once.
            again = self.list_snapshots()
            left = unexplained(again)
            require(not left, f"{len(left)} recovery points")
            self.judge(again)
        return ""

    @property
    def id_arn(self):
        """The cluster's ARN with its resource id for its name, which AWS Backup may use."""
        return self.arn.rsplit(":", 1)[0] + ":" + self.resource_id

    def no_backup_plan(self):
        self.cluster
        covering = unsure = total = 0
        for plan in self.aws.pages("backup", "list-backup-plans", "BackupPlansList"):
            plan_id = field(plan, "BackupPlanId", str, "a backup plan")
            for entry in self.aws.pages("backup", "list-backup-selections", "BackupSelectionsList",
                                        f"--backup-plan-id={plan_id}"):
                selection_id = field(entry, "SelectionId", str, "a backup selection")
                answer = self.aws.call("backup", "get-backup-selection", f"--backup-plan-id={plan_id}",
                                       f"--selection-id={selection_id}")
                verdict = self.covers(field(answer, "BackupSelection", dict, "a backup selection"))
                total += 1
                covering += verdict is True
                unsure += verdict is None
        require(not covering, f"{covering} of {total} backup selections cover the cluster")
        require(not unsure, f"cannot decide: whether {unsure} of {total} backup selections cover the cluster")
        return f"{total} backup selections"

    def covers(self, selection):
        """Whether a backup selection takes in the cluster: True, False, or None if that cannot be decided.

        Resources and ListOfTags each add resources; NotResources and Conditions take away from Resources.
        """
        def strings(name):
            value = selection.get(name)
            require(value is None or isinstance(value, list) and all(isinstance(v, str) for v in value),
                    f"unexpected answer: a backup selection has no usable {name}")
            return value or []

        known = {"SelectionName", "IamRoleArn", "Resources", "NotResources", "ListOfTags", "Conditions"}
        if set(selection) - known:
            return None
        resources, excluded = strings("Resources"), strings("NotResources")
        conditions = selection.get("Conditions") or {}
        require(isinstance(conditions, dict), "unexpected answer: a backup selection has no usable Conditions")
        by_condition = self.all_conditions(conditions)
        listed = [self.tag_matches("StringEquals", c) if c.get("ConditionType") == "STRINGEQUALS" else None
                  for c in items(selection, "ListOfTags", "a backup selection")]
        by_tag = True if True in listed else None if None in listed else False

        by_resource = any_pattern(resources, self.arn)
        if by_resource is False:
            by_resource = None if any_pattern(resources, self.id_arn) is not False else False
        if not resources:
            # Conditions alone may select from everything; with nothing at all, the meaning is unknown.
            by_resource = None if any(conditions.values()) or not listed else False
        if by_resource is not False and (by_condition is False or any_pattern(excluded, self.arn, exact=True)):
            by_resource = False
        elif by_resource is True and (by_condition is None or excluded and any_pattern(excluded, self.arn) is None):
            by_resource = None
        return True if True in (by_resource, by_tag) else None if None in (by_resource, by_tag) else False

    def all_conditions(self, conditions):
        results = []
        for operator, entries in conditions.items():
            entries = items(conditions, operator, "a backup selection")
            results += [self.tag_matches(operator, c, needs_prefix=True) for c in entries]
        return False if False in results else None if None in results else True

    def tag_matches(self, operator, condition, needs_prefix=False):
        """Whether the cluster's tags meet one condition, or None if that cannot be decided."""
        key = field(condition, "ConditionKey", str, "a tag condition")
        value = field(condition, "ConditionValue", str, "a tag condition")
        if needs_prefix and not key.startswith(TAG_PREFIX):
            return None
        key = key.removeprefix(TAG_PREFIX)
        tags = {field(t, "Key", str, "a tag"): field(t, "Value", str, "a tag")
                for t in field(self.cluster, "TagList", list, "the cluster")}
        negated = operator in ("StringNotEquals", "StringNotLike")
        if operator not in ("StringEquals", "StringLike") and not negated or "?" in key + value:
            return None
        like = operator in ("StringLike", "StringNotLike")
        if "*" in key or "*" in value and not like:
            return None

        def same(pattern, text):
            return wildcard(pattern, text) if like else pattern == text

        if key in tags and same(value, tags[key]):
            return not negated
        # Differing only in case is not a clear answer.
        if any(k.lower() == key.lower() and same(value.lower(), v.lower()) for k, v in tags.items()):
            return None
        return negated


def any_pattern(patterns, arn, exact=False):
    """Whether any resource pattern matches: True, False, or None if one cannot be decided."""
    if any(wildcard(p, arn) for p in patterns):
        return True
    if exact:
        return False
    return None if any(re.search(r"[?\[\]{}$]", p) or wildcard(p.lower(), arn.lower()) for p in patterns) else False


def too_wide(cidr):
    try:
        network = ipaddress.ip_network(cidr, strict=False)
    except ValueError:
        raise Unproven("unexpected answer: an address range is malformed") from None
    if network.version == 6 and network.subnet_of(PRIVATE_V6):
        return False
    return network.prefixlen < WIDEST[network.version]


CHECKS = [
    (f"the ARN and the cluster are in {REGION}", Cluster.in_region),
    ("storage is encrypted", Cluster.encrypted),
    ("deletion protection is on", Cluster.protected),
    (f"automated backups are kept 1 to {MAX_BACKUP_DAYS} days", Cluster.backup_retention),
    (f"logs in CloudWatch, if any, are kept {MAX_LOG_DAYS} days or less", Cluster.log_retention),
    ("no instance is publicly accessible", Cluster.not_public),
    ("no security group is open to everyone or to a very wide range", Cluster.security_groups),
    ("no manual snapshot keeps the data longer", Cluster.no_snapshots),
    ("no snapshot export keeps the data longer", Cluster.no_exports),
    ("no retained automated backup is of this cluster", Cluster.leftovers),
    ("no AWS Backup recovery point", Cluster.no_recovery_points),
    ("no AWS Backup plan covers the cluster", Cluster.no_backup_plan),
]


def check(arn, created, runner):
    """Return (lines to print, passed)."""
    cluster = Cluster(Aws(runner), arn, created)
    lines, good = [], 0
    for name, test in CHECKS:
        try:
            detail, word = test(cluster), "ok  "
            good += 1
        except Unproven as error:
            detail, word = str(error), "FAIL"
        except Exception as error:  # a traceback could quote an answer
            detail, word = f"could not be checked ({type(error).__name__})", "FAIL"
        lines.append(f"{word} {name}" + (f": {detail}" if detail else ""))
    lines.append(f"{good} of {len(CHECKS)} checks ok")
    return lines, good == len(CHECKS)


def date_argument(text):
    try:
        value = datetime.datetime.strptime(text, "%Y-%m-%d").date()
    except ValueError:
        raise argparse.ArgumentTypeError("use YYYY-MM-DD") from None
    if value > datetime.datetime.now(datetime.timezone.utc).date():
        raise argparse.ArgumentTypeError("the date is in the future")
    return value


def main(argv=None, runner=run_aws):
    parser = argparse.ArgumentParser(prog="check-db-cluster.py", allow_abbrev=False,
                                     description="Check the database cluster's settings and copies. Read-only.")
    parser.add_argument("--database-created", type=date_argument, metavar="YYYY-MM-DD",
                        help="the UTC date of step 2 of the first deployment (infra/README.md)")
    parser.add_argument("cluster_arn", nargs="?", metavar="CLUSTER_ARN", help="default: DB_CLUSTER_ARN")
    args, extra = parser.parse_known_args(argv)
    if extra:  # argparse would repeat them, and one may be the ARN
        parser.error("unexpected arguments")
    arn = args.cluster_arn or os.environ.get("DB_CLUSTER_ARN", "")
    if not CLUSTER_ARN.fullmatch(arn):
        parser.error("give the ARN of an RDS cluster, as an argument or in DB_CLUSTER_ARN")
    lines, passed = check(arn, args.database_created, runner)
    print("\n".join(lines))
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
