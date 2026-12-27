#!/usr/bin/env python3
"""Check a Terraform plan before it is applied.

Usage: terraform show -json PLAN | check-plan.py --project P --environment E [--allow-delete ADDRESS]...
       [--allow-domain HOSTNAME] [FILE|-]

Refused whatever flags are given: database resources (aws_rds_*, aws_db_*) with any action, even no-op; a disabled
KMS key; and a delete, replace or forget of a table, a key, anything aws_secretsmanager_* or a DNS record other
than the hostname's CNAME. One exception: a replace (not a forget) of an aws_secretsmanager_secret_version, which
rotates a password, passes with --allow-delete if it keeps the same secret.
The custom domain's resources (certificate, API domain, Cloudflare records) change only with --allow-domain.
Terraform reports a -target plan as incomplete, so one is always refused; review such a plan by eye.
Exit 0 pass, 1 plan refused, 2 unusable input or usage. Never prints an attribute value.
"""
import argparse
import json
import re
import sys

# Tables, keys and secrets are never deleted, replaced or forgotten, whatever flags are given.
PROTECTED = {
    "aws_dynamodb_table", "aws_dynamodb_table_replica", "aws_dynamodb_global_table",
    "aws_kms_key", "aws_kms_external_key", "aws_kms_replica_key", "aws_kms_replica_external_key",
}
# The same for every Secrets Manager type, known or not, except a replace of a secret version.
SM_PREFIX = "aws_secretsmanager_"
ROTATABLE = "aws_secretsmanager_secret_version"
# Database resources are not allowed in this plan, even unchanged.
DATABASES = ("aws_rds_", "aws_db_")

# The custom domain: these and anything cloudflare_* need --allow-domain, and have their own rules.
DOMAIN_TYPES = {"aws_acm_certificate", "aws_acm_certificate_validation", "aws_apigatewayv2_domain_name",
                "aws_apigatewayv2_api_mapping"}

# type: (own names, parent links). "tags" means the project and environment tags.
CHECKS = {
    "aws_acm_certificate": (["tags"], []),
    "aws_apigatewayv2_domain_name": (["tags"], []),
    "aws_apigatewayv2_api": (["name"], []),
    "aws_apigatewayv2_integration": ([], []),
    "aws_apigatewayv2_route": ([], []),
    "aws_apigatewayv2_stage": (["tags"], []),
    "aws_budgets_budget": (["name"], []),
    "aws_cloudwatch_event_rule": (["name"], []),
    "aws_cloudwatch_event_target": (["target_id"], ["rule"]),
    "aws_cloudwatch_log_group": (["name"], []),
    "aws_cloudwatch_log_metric_filter": (["name"], ["log_group_name"]),
    "aws_cloudwatch_metric_alarm": (["alarm_name"], []),
    "aws_dynamodb_table": (["name"], []),
    "aws_iam_role": (["name"], []),
    "aws_iam_role_policy": (["name"], ["role"]),
    "aws_kms_alias": (["name"], []),
    "aws_kms_key": (["tags"], []),
    "aws_lambda_function": (["function_name"], []),
    "aws_lambda_function_event_invoke_config": (["function_name"], []),
    "aws_lambda_permission": (["statement_id"], ["function_name"]),
    "aws_secretsmanager_secret": (["name"], []),
    "aws_secretsmanager_secret_version": ([], ["secret_id"]),
    "aws_sns_topic": (["name"], []),
    "aws_sns_topic_policy": ([], ["arn"]),
    "aws_sns_topic_subscription": ([], ["topic_arn"]),
}

ACTIONS = {
    ("no-op",): "no-op",
    ("create",): "create",
    ("update",): "update",
    ("delete",): "delete",
    ("delete", "create"): "replace",
    ("create", "delete"): "replace",
    ("create", "forget"): "replace",
    ("forget",): "forget",
}
# Which of before and after each kind of change must carry.
SIDES = {
    "no-op": (), "create": ("after",), "update": ("before", "after"), "delete": ("before",),
    "replace": ("before", "after"), "forget": ("before",),
}


class Unusable(Exception):
    """The input is not a plan this script understands. The message is fixed text."""


def require(ok, message):
    if not ok:
        raise Unusable(message)


def mask(address):
    """Hide any index key that is not a short plain identifier."""
    index = r'\[(?:"(?:\\.|[^"\\])*"|\d+)\]'
    if not re.fullmatch(rf"(?:[A-Za-z0-9_.-]|{index})+", address):
        return "(unprintable address)"

    def key(match):
        text = match[0][1:-1].strip('"')
        plain = re.fullmatch(r"[A-Za-z0-9_-]{1,40}", text) and not re.search(r"\d{12}", text)
        return match[0] if plain else "[*]"

    return re.sub(index, key, address)


def unique(pairs):
    out = dict(pairs)
    require(len(out) == len(pairs), "a JSON object repeats a key")
    return out


def load(data):
    try:
        plan = json.loads(data.decode("utf-8"), object_pairs_hook=unique)
    except (ValueError, RecursionError):
        raise Unusable("the input is not valid JSON") from None
    require(isinstance(plan, dict), "the input is not a plan")
    version = plan.get("format_version")
    require(isinstance(version, str) and re.fullmatch(r"1\.\d+", version), "unsupported format_version")
    if "resource_changes" not in plan:
        # Only an empty plan may omit the list; a state file has no planned_values.
        planned = plan.get("planned_values")
        require(planned in ({}, {"root_module": {}}) and "values" not in plan, "there is no resource_changes list")
    require(isinstance(plan.get("resource_changes", []), list), "resource_changes is not a list")
    return plan


def value_problem(prefix, project, environment, rtype, attr, value):
    """Return why a known value is not ours, or None."""
    if attr == "tags":
        ours = isinstance(value, dict) and value.get("project") == project and value.get("environment") == environment
        return None if ours else "project and environment tags are not ours"
    if not isinstance(value, str):
        return f"{attr} is missing"
    if rtype == "aws_kms_alias":
        prefix = "alias/" + prefix
    if attr in ("arn", "topic_arn", "secret_id"):
        value = value.split(":")[-1]
    return None if value.startswith(prefix) else f"{attr} is not ours"


def check_names(change, rtype, project, environment):
    """Return (problems, things that could not be checked) for one touched resource."""
    prefix = f"{project}-{environment}-"
    primary, parents = CHECKS[rtype]
    problems, unchecked = [], []
    for side in ("before", "after"):
        values = change.get(side)
        if values is None:
            continue
        require(isinstance(values, dict), "before or after is not an object")
        unknown = change.get("after_unknown") if side == "after" else None
        for attr in primary + parents:
            hidden = unknown is True or (isinstance(unknown, dict) and unknown.get(attr) not in (None, False, {}))
            # For tags only the two we read matter; other keys may still be unknown.
            if hidden and attr == "tags" and unknown is not True and isinstance(unknown["tags"], dict):
                hidden = bool(unknown["tags"].get("project") or unknown["tags"].get("environment"))
            if hidden and attr in parents:
                unchecked.append(f"{attr} is not checkable until applied")
            elif hidden:
                problems.append(f"{attr} is not known")
            else:
                problem = value_problem(prefix, project, environment, rtype, attr, values.get(attr))
                if problem:
                    problems.append(f"{problem} ({side})")
    return problems, unchecked


def has_unknown(value):
    """Whether an after_unknown entry marks anything as known only after apply."""
    if isinstance(value, (dict, list)):
        return any(map(has_unknown, value.values() if isinstance(value, dict) else value))
    return value is True


def hidden(change, side, attr):
    unknown = change.get("after_unknown") if side == "after" else None
    return unknown is True or (isinstance(unknown, dict) and has_unknown(unknown.get(attr)))


def same_secret(change):
    before, after = ((change.get(side) or {}).get("secret_id") for side in ("before", "after"))
    return isinstance(before, str) and before != "" and before == after and not hidden(change, "after", "secret_id")


def zone_names(plan):
    """Zone id to name, from the cloudflare_zone data sources the plan read."""
    zones = {}
    modules = [((plan.get("prior_state") or {}).get("values") or {}).get("root_module") or {}]
    while modules:
        module = modules.pop()
        modules += module.get("child_modules", [])
        for resource in module.get("resources", []):
            values = resource.get("values") or {}
            if resource.get("mode") == "data" and resource.get("type") == "cloudflare_zone":
                if isinstance(values.get("id"), str) and isinstance(values.get("name"), str):
                    zones[values["id"]] = values["name"]
    return zones


def domain_index(changes, domain, prefix):
    """What the domain rules compare with, from every managed resource, no-ops included."""
    found = {"arns": set(), "api_ids": set(), "targets": set(), "new_certificate": False}
    for item in changes:
        if item.get("mode") != "managed":
            continue
        change, rtype = item["change"], item.get("type")
        for side in ("before", "after"):
            values = change.get(side)
            if not isinstance(values, dict):
                continue

            def known(attr):
                value = values.get(attr)
                return value if isinstance(value, str) and not hidden(change, side, attr) else None

            if rtype == "aws_acm_certificate" and known("domain_name") == domain:
                found["arns"] |= {known("arn")} - {None}
                actions = change.get("actions")
                if side == "after" and isinstance(actions, list) and "create" in actions:
                    found["new_certificate"] = True
            elif side == "before":
                continue  # a target or API id must still be there after the apply
            elif rtype == "aws_apigatewayv2_domain_name" and known("domain_name") == domain:
                targets = configured(change, side, "target_domain_name")
                found["targets"] |= {t for t, unknown in targets if not unknown and isinstance(t, str) and t}
            elif rtype == "aws_apigatewayv2_api" and (known("name") or "").startswith(prefix):
                found["api_ids"] |= {known("id")} - {None, ""}
    return found


def configured(change, side, attr):
    """(value, unknown) of attr in each domain_name_configuration block of one side."""
    blocks = change[side].get("domain_name_configuration") or []
    marks = change.get("after_unknown") if side == "after" else None
    if isinstance(marks, dict):
        marks = marks.get("domain_name_configuration")
    if marks is True:
        return [(None, True)]
    require(isinstance(blocks, list) and all(isinstance(b, dict) for b in blocks), "a nested block is not a list")
    marks = marks if isinstance(marks, list) else []
    marks = [marks[i] if i < len(marks) else None for i in range(len(blocks))]
    return [(block.get(attr), mark is True or (isinstance(mark, dict) and has_unknown(mark.get(attr))))
            for block, mark in zip(blocks, marks)]


def record_role(change, side, domain, zones, creating):
    """Which of our two DNS records one side of a change is: "cname", "validation" or None."""
    values = change[side]
    zone_id = values.get("zone_id")
    zone = zones.get(zone_id) if isinstance(zone_id, str) and not hidden(change, side, "zone_id") else None
    if not zone or not domain.endswith("." + zone):
        return None
    # Record names may be relative to the zone or full.
    hosts = (domain, domain[:-len(zone) - 1])
    if hidden(change, side, "name"):
        return "validation" if creating and (hidden(change, side, "type") or values.get("type") == "CNAME") else None
    name = values.get("name")
    if not isinstance(name, str):
        return None
    typed = hidden(change, side, "type")
    if name in hosts:
        return "cname" if not typed and values.get("type") == "CNAME" else None
    label, _, rest = name.partition(".")
    if rest in hosts and re.fullmatch(r"_[A-Za-z0-9_-]+", label) and (typed or values.get("type") == "CNAME"):
        return "validation"
    return None


def check_record(change, role, unknown, targets):
    """Return (problems, things that could not be checked) for the new values of a DNS record."""
    values, problems, unchecked = change["after"], [], []
    if values.get("proxied") is not False or hidden(change, "after", "proxied"):
        problems.append("proxied must be known and false")
    overwrite = values.get("allow_overwrite")
    if (overwrite is not None and overwrite is not False) or hidden(change, "after", "allow_overwrite"):
        problems.append("allow_overwrite must be absent, null or false")
    unknown("name")
    unknown("type")
    suffix = {"cname": ".execute-api.eu-west-1.amazonaws.com", "validation": ".acm-validations.aws"}.get(role)
    listed = unknown("content")
    # value is the deprecated spelling of content; it is normally unknown when content is used.
    for attr in ("content", "value"):
        if attr == "content" and listed:
            continue
        if attr == "value" and hidden(change, "after", attr):
            if not listed:
                unchecked.append(f"{attr} is known only after apply")
            continue
        target = values.get(attr)
        if not suffix or (attr == "value" and target is None):
            continue
        if not (isinstance(target, str) and target.endswith(suffix)):
            problems.append(f"{attr} is not an expected target")
        elif role == "cname" and target not in targets:
            problems.append(f"{attr} is not a known target of the hostname's API domain in this plan")
    return problems, unchecked


def same_content(change):
    """Whether a change to a record leaves its content as it was, as far as the plan shows."""
    before, after = change.get("before"), change.get("after")
    if not isinstance(before, dict) or not isinstance(after, dict):
        return False
    old = before.get("content")
    if not isinstance(old, str) or hidden(change, "after", "content") or after.get("content") != old:
        return False
    return hidden(change, "after", "value") or after.get("value") in (None, old)


def check_mapping(change, unknown, api_ids):
    """Return the problems with the new values of the API mapping."""
    values, problems = change["after"], []
    if "api_mapping_key" not in values or values["api_mapping_key"] not in (None, "") \
            or hidden(change, "after", "api_mapping_key"):
        problems.append("api_mapping_key must be known and empty")
    if not unknown("api_id") and values.get("api_id") not in api_ids:
        problems.append("api_id is not one of our APIs in this plan")
    if not unknown("stage") and values.get("stage") != "$default":
        problems.append("stage must be $default")
    return problems


def check_domain(change, kind, rtype, domain, zones, index):
    """Return (problems, things that could not be checked, DNS record role) for one domain resource."""
    problems, unchecked, roles = [], [], []
    if rtype.startswith("cloudflare_") and rtype != "cloudflare_record":
        return ["this Cloudflare type is not allowed"], [], None
    for side in ("before", "after"):
        values = change.get(side)
        if values is None:
            continue
        require(isinstance(values, dict), "before or after is not an object")

        def unknown(attr):
            if not hidden(change, side, attr):
                return False
            unchecked.append(f"{attr} is known only after apply")
            return True

        def must_be_domain():
            if values.get("domain_name") != domain or hidden(change, side, "domain_name"):
                problems.append(f"domain_name is not the --allow-domain name ({side})")

        if rtype == "aws_acm_certificate":
            must_be_domain()
            unknown("subject_alternative_names")
            names = values.get("subject_alternative_names") or []
            if not isinstance(names, list) or any(name not in (None, domain) for name in names):
                problems.append(f"subject_alternative_names holds another name ({side})")
        elif rtype == "aws_apigatewayv2_domain_name":
            must_be_domain()
            for arn, later in configured(change, side, "certificate_arn") if side == "after" else ():
                if later:
                    unchecked.append("domain_name_configuration.certificate_arn is known only after apply")
                elif arn not in index["arns"]:
                    problems.append("certificate_arn is not the hostname's certificate in this plan (after)")
        elif rtype == "aws_apigatewayv2_api_mapping":
            if not unknown("domain_name"):
                must_be_domain()
            if side == "after":
                problems += check_mapping(change, unknown, index["api_ids"])
        elif rtype == "aws_acm_certificate_validation":
            if not unknown("certificate_arn") and values.get("certificate_arn") not in index["arns"]:
                problems.append(f"certificate_arn is not the hostname's certificate in this plan ({side})")
        else:
            creating = kind == "create" and index["new_certificate"]
            role = record_role(change, side, domain, zones, creating)
            roles.append(role)
            if role is None:
                problems.append(f"not the hostname's CNAME or validation record, by zone, name and type ({side})")
            if side == "after":
                wrong, unsure = check_record(change, role, unknown, index["targets"])
                problems += wrong
                unchecked += unsure

    role = roles[0] if roles and len(set(roles)) == 1 else None
    if len(set(roles)) > 1:
        problems.append("the record changes into another record")
    if role == "validation" and (kind == "update" or change.get("importing") is not None) \
            and not same_content(change):
        problems.append("an update or import must not change the validation record's content")
    # Removing the validation record would stop certificate renewal, so no flag allows it.
    if rtype == "cloudflare_record" and kind in ("delete", "replace", "forget"):
        if change.get("before") is None or roles[0] != "cname":
            problems.append("only the hostname's CNAME record may be deleted, replaced or forgotten")
    return problems, unchecked, role


def check(plan, project, environment, allowed, domain=None):
    """Return (lines to print, passed)."""
    groups = {name: [] for name in ("create", "update", "delete", "replace", "import", "forget")}
    unchecked, problems, used, data_sources = [], [], set(), 0
    records, domain_changes, mappings = [], 0, 0
    zones = zone_names(plan) if domain else {}

    if plan.get("errored", False) is not False:
        problems.append("the plan errored")
    if plan.get("complete", True) is not True:
        problems.append("the plan is not complete")
    for key in ("deferred_changes", "deferred_action_invocations", "action_invocations"):
        if plan.get(key) not in (None, []):
            problems.append(f"the plan has {key}")

    changes = plan.get("resource_changes", [])
    require(all(isinstance(i, dict) and isinstance(i.get("change"), dict) for i in changes),
            "a resource change is not an object or lacks its change")
    index = domain_index(changes, domain, f"{project}-{environment}-") if domain else None

    for item in changes:
        address, rtype, change = item.get("address"), item.get("type"), item.get("change")
        require(isinstance(address, str) and isinstance(rtype, str) and isinstance(change, dict),
                "a resource change lacks its address, type or change")
        if item.get("mode") == "data":
            data_sources += 1
            continue
        shown = mask(address)
        if item.get("mode") != "managed":
            problems.append(f"{shown}: unknown mode")
            continue
        actions = change.get("actions")
        require(isinstance(actions, list) and all(isinstance(a, str) for a in actions), "actions is not a list")
        kind = ACTIONS.get(tuple(actions))
        if kind is None:
            problems.append(f"{shown}: unknown actions")
            continue
        importing = change.get("importing") is not None
        if kind != "no-op":
            groups[kind].append(shown)
        if importing:
            groups["import"].append(shown)

        if kind in ("delete", "replace", "forget") and address in allowed:
            used.add(address)
        if rtype.startswith(DATABASES):
            problems.append(f"{shown}: database resources are not allowed in this plan")
            continue
        if kind in ("delete", "replace", "forget"):
            # A rotation deletes and creates; ("create", "forget") is also a replace but is not one.
            rotation = rtype == ROTATABLE and kind == "replace" and "delete" in actions
            if rtype in PROTECTED or (rtype.startswith(SM_PREFIX) and not rotation):
                problems.append(f"{shown}: a table, key or secret must never be deleted, replaced or forgotten")
            elif address not in allowed:
                problems.append(f"{shown}: {kind} needs --allow-delete with this exact address")
            elif rotation and not same_secret(change):
                problems.append(f"{shown}: a replaced secret version must keep the same, known secret_id")

        if kind == "no-op" and not importing:
            continue
        after = change.get("after")
        if rtype == "aws_kms_key" and isinstance(after, dict) \
                and (after.get("is_enabled") is False or hidden(change, "after", "is_enabled")):
            problems.append(f"{shown}: a KMS key must not be disabled")
        if kind == "update" and rtype.startswith(("aws_kms_", SM_PREFIX)):
            unchecked.append(f"{shown}: contents changed")
        if kind == "create" and rtype == ROTATABLE and isinstance(after, dict) and after.get("secret_id") \
                and not hidden(change, "after", "secret_id"):
            unchecked.append(f"{shown}: a new value on an existing secret")
        domain_type = rtype in DOMAIN_TYPES or rtype.startswith("cloudflare_")
        if domain_type and not domain:
            problems.append(f"{shown}: a domain resource can only change with --allow-domain")
            continue
        if rtype not in CHECKS and not domain_type:
            label = rtype if re.fullmatch(r"[a-z0-9_]+", rtype) else "(unprintable)"
            problems.append(f"{shown}: type {label} is not in the table in check-plan.py; add it there")
            continue
        if any(change.get(side) is None for side in SIDES[kind] + (("after",) if importing else ())):
            problems.append(f"{shown}: before or after is missing")
        if domain_type:
            domain_changes += 1
            mappings += rtype == "aws_apigatewayv2_api_mapping"
            wrong, unsure, role = check_domain(change, kind, rtype, domain, zones, index)
            problems += [f"{shown}: {w}" for w in wrong]
            unchecked += [f"{shown}: {u}" for u in unsure]
            records += [role] if role else []
            if rtype not in CHECKS:
                continue
        if CHECKS[rtype] == ([], []):
            unchecked.append(f"{shown}: {rtype} has no name or tags to check")
            continue
        wrong, unsure = check_names(change, rtype, project, environment)
        problems += [f"{shown}: {w}" for w in wrong]
        unchecked += [f"{shown}: {u}" for u in unsure]

    for address in allowed:
        if address not in used:
            problems.append(f"--allow-delete {mask(address)} matches no delete, replace or forget")
    if domain and not domain_changes:
        problems.append("--allow-domain matches no change in the plan")
    for role, label in (("cname", "CNAME"), ("validation", "validation")):
        if records.count(role) > 1:
            problems.append(f"more than one {label} record changes")
    if mappings > 1:
        problems.append("more than one API mapping changes")

    shown_groups = {k: v for k, v in groups.items() if v or k not in ("import", "forget")}
    lines = [", ".join(f"{k}: {len(v)}" for k, v in shown_groups.items()), f"data sources ignored: {data_sources}"]
    for title, entries in [*shown_groups.items(), ("NOT CHECKED, read these yourself", unchecked),
                           ("problems", problems)]:
        if entries:
            lines += [f"{title}:", *(f"  {entry}" for entry in entries)]
    lines.append("Policies and other contents are not examined.")
    lines.append("REFUSED" if problems else "PASS")
    return lines, not problems


def name_argument(text):
    if not re.fullmatch(r"[a-z0-9-]+", text):
        raise argparse.ArgumentTypeError("use only a-z, 0-9 and -")
    return text


def domain_argument(text):
    label = r"[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?"
    if len(text) > 253 or not re.fullmatch(rf"{label}(\.{label}){{2,}}", text):
        raise argparse.ArgumentTypeError("use a lower-case DNS name with at least three labels")
    return text


def main(argv=None):
    parser = argparse.ArgumentParser(prog="check-plan.py", allow_abbrev=False,
                                     description="Check `terraform show -json` output before apply.",
                                     epilog="A -target plan is incomplete, so it is always refused; review it by eye.")
    parser.add_argument("--project", required=True, type=name_argument)
    parser.add_argument("--environment", required=True, type=name_argument)
    parser.add_argument("--allow-delete", action="append", default=[], metavar="ADDRESS")
    parser.add_argument("--allow-domain", action="append", default=[], type=domain_argument, metavar="HOSTNAME")
    parser.add_argument("file", nargs="?", default="-")
    args = parser.parse_args(argv)
    if len(args.allow_domain) > 1:
        parser.error("--allow-domain may be given only once")
    try:
        if args.file == "-":
            data = sys.stdin.buffer.read()
        else:
            with open(args.file, "rb") as handle:
                data = handle.read()
        lines, passed = check(load(data), args.project, args.environment, args.allow_delete, *args.allow_domain)
    except Exception as error:  # a traceback could quote the plan
        reason = str(error) if isinstance(error, Unusable) else f"cannot read the input ({type(error).__name__})"
        print(f"error: {reason}", file=sys.stderr)
        print("REFUSED")
        return 2
    print("\n".join(lines))
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
