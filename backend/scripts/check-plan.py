#!/usr/bin/env python3
"""Check a Terraform plan before it is applied.

Usage: terraform show -json PLAN | check-plan.py --project P --environment E [--allow-delete ADDRESS]...
       [--allow-domain HOSTNAME [--allow-site HOSTNAME]] [--allow-lower-origin-lock] [FILE|-]

Refused whatever flags are given: database resources (aws_rds_*, aws_db_*) with any action, even no-op; a disabled
KMS key; and a delete, replace or forget of a table, a key, anything aws_secretsmanager_* or a DNS record other
than the hostname's CNAME. One exception: a replace (not a forget) of an aws_secretsmanager_secret_version, which
rotates a password, passes with --allow-delete if it keeps the same secret.
The custom domain's resources (certificate, API domain, Cloudflare records) change only with --allow-domain.
The CloudFront distribution, and the website's certificate name and records, also need --allow-site. The hostname's
CNAME may point only at its API domain or at that distribution. The flat-rate plan must be FREE. The new settings of
the distribution, web ACL, public access block, bucket policy and API stage are checked, see check_settings. Once the
API function checks the origin secret, that is turned down or off only by an update with --allow-lower-origin-lock.
The website's validation record may be deleted, with --allow-delete, only together with the edge certificate, and the
old sign-in route only once the new ones are in the plan. No other route may be removed.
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
DISTRIBUTION = "aws_cloudfront_distribution"
DOMAIN_TYPES = {"aws_acm_certificate", "aws_acm_certificate_validation", "aws_apigatewayv2_domain_name",
                "aws_apigatewayv2_api_mapping", DISTRIBUTION}
SUBSCRIPTION = "aws_pricingplanmanager_subscription"
WEB_ACL = "aws_wafv2_web_acl"
BUCKET = "aws_s3_bucket"
BUCKET_POLICY = "aws_s3_bucket_policy"
PUBLIC_ACCESS = "aws_s3_bucket_public_access_block"
FUNCTION = "aws_lambda_function"
ROUTE = "aws_apigatewayv2_route"
STAGE = "aws_apigatewayv2_stage"
# What is new or changed in these is listed for the reader.
LISTED = {DISTRIBUTION, WEB_ACL, BUCKET_POLICY, "aws_cloudfront_function"}
CACHING_DISABLED = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad"  # AWS's managed policy
SIGN_IN_PATHS = {"/v1/auth/google", "/v1/auth/nonce", "/v1/web/session"}
TRANSFORMATIONS = {"method": ["NONE"], "path": ["URL_DECODE", "NORMALIZE_PATH"]}
CACHED_ERRORS = {404, 414, 500, 501, 502, 503, 504}  # CloudFront keeps these unless told not to
OLD_ROUTE = "ANY /v1/auth/{proxy+}"
THROTTLED = {f"POST /v1/{path}" for path in ("auth/google", "auth/logout", "auth/nonce", "auth/refresh", "web/session")}
MAX_RATE, MAX_BURST = 100, 200  # as in modules/service/variables.tf
ACCESS_LOG = {
    "requestId": "$context.requestId", "routeKey": "$context.routeKey", "status": "$context.status",
    "responseLength": "$context.responseLength", "responseLatency": "$context.responseLatency",
    "errorCode": "$context.error.responseType",
}
LOCK_MODES = ("off", "log", "enforce")

# type: (own names, parent links). "tags" means the project and environment tags.
CHECKS = {
    "aws_acm_certificate": (["tags"], []),
    "aws_apigatewayv2_domain_name": (["tags"], []),
    "aws_apigatewayv2_api": (["name"], []),
    "aws_apigatewayv2_integration": ([], []),
    ROUTE: ([], []),
    STAGE: (["tags"], []),
    "aws_budgets_budget": (["name"], []),
    DISTRIBUTION: (["tags"], []),
    "aws_cloudfront_function": (["name"], []),
    "aws_cloudfront_origin_access_control": (["name"], []),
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
    FUNCTION: (["function_name"], []),
    "aws_lambda_function_event_invoke_config": (["function_name"], []),
    "aws_lambda_permission": (["statement_id"], ["function_name"]),
    SUBSCRIPTION: ([], []),
    BUCKET: (["bucket_prefix", "tags"], []),
    BUCKET_POLICY: ([], ["bucket"]),
    PUBLIC_ACCESS: ([], ["bucket"]),
    "aws_s3_bucket_server_side_encryption_configuration": ([], ["bucket"]),
    "aws_secretsmanager_secret": (["name"], []),
    "aws_secretsmanager_secret_version": ([], ["secret_id"]),
    "aws_sns_topic": (["name"], []),
    "aws_sns_topic_policy": ([], ["arn"]),
    "aws_sns_topic_subscription": ([], ["topic_arn"]),
    WEB_ACL: (["name"], []),
    "random_password": ([], []),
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


def domain_index(changes, domain, site, prefix):
    """What the domain rules compare with, from every managed resource, no-ops included."""
    found = {"arns": set(), "api_ids": set(), "targets": set(), "cdn": set(), "new_certificate": False,
             "edge_certificate_deleted": False}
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
                if side == "before" and actions == ["delete"] \
                        and site and site in (values.get("subject_alternative_names") or []):
                    found["edge_certificate_deleted"] = True
            elif side == "before":
                continue  # a target or API id must still be there after the apply
            elif rtype == "aws_apigatewayv2_domain_name" and known("domain_name") == domain:
                targets = configured(change, side, "target_domain_name")
                found["targets"] |= {t for t, unknown in targets if not unknown and isinstance(t, str) and t}
            elif rtype == DISTRIBUTION and not hidden(change, side, "aliases") \
                    and domain in (values.get("aliases") or []):
                found["cdn"] |= {known("domain_name")} - {None, ""}
            elif rtype == "aws_apigatewayv2_api" and (known("name") or "").startswith(prefix):
                found["api_ids"] |= {known("id")} - {None, ""}
    return found


def configured(change, side, attr, name="domain_name_configuration"):
    """(value, unknown) of attr in each block called name of one side."""
    blocks = change[side].get(name) or []
    marks = change.get("after_unknown") if side == "after" else None
    if isinstance(marks, dict):
        marks = marks.get(name)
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


def check_record(change, role, unknown, index, site):
    """Return (problems, things that could not be checked) for the new values of a DNS record, the site's or not."""
    values, problems, unchecked = change["after"], [], []
    if values.get("proxied") is not False or hidden(change, "after", "proxied"):
        problems.append("proxied must be known and false")
    overwrite = values.get("allow_overwrite")
    if (overwrite is not None and overwrite is not False) or hidden(change, "after", "allow_overwrite"):
        problems.append("allow_overwrite must be absent, null or false")
    unknown("name")
    unknown("type")
    suffix = {"cname": (".cloudfront.net",) if site else (".execute-api.eu-west-1.amazonaws.com", ".cloudfront.net"),
              "validation": ".acm-validations.aws"}.get(role)
    targets = index["cdn"] if site else index["cdn"] | index["targets"]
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
            problems.append(f"{attr} is not a known target of the hostname in this plan")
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


def check_domain(change, kind, rtype, domain, site, zones, index):
    """Return (problems, things that could not be checked, DNS record role, whether it is the site's)."""
    problems, unchecked, roles, for_site = [], [], [], False
    if rtype.startswith("cloudflare_") and rtype != "cloudflare_record":
        return ["this Cloudflare type is not allowed"], [], None, False
    if rtype == DISTRIBUTION and not site:
        return ["a distribution can only change with --allow-site"], [], None, False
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
            if not isinstance(names, list) or any(name not in (None, domain, site) for name in names):
                problems.append(f"subject_alternative_names holds another name ({side})")
            elif site and site in names:
                for_site = True
        elif rtype == DISTRIBUTION:
            for_site = True
            aliases = values.get("aliases")
            if hidden(change, side, "aliases") or not isinstance(aliases, list) \
                    or not all(isinstance(a, str) for a in aliases) or sorted(aliases) != sorted([domain, site]):
                problems.append(f"aliases are not exactly the --allow-domain and --allow-site names ({side})")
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
            for_site = False
            if role is None and site:
                role = record_role(change, side, site, zones, creating)
                for_site = role is not None
            roles.append((role, for_site))
            if role is None:
                problems.append(f"not the hostname's CNAME or validation record, by zone, name and type ({side})")
            if side == "after":
                wrong, unsure = check_record(change, role, unknown, index, for_site)
                problems += wrong
                unchecked += unsure

    role = roles[0][0] if roles and len(set(roles)) == 1 else None
    if len(set(roles)) > 1:
        problems.append("the record changes into another record")
    if role == "validation" and (kind == "update" or change.get("importing") is not None) \
            and not same_content(change):
        problems.append("an update or import must not change the validation record's content")
    # Removing the validation record would stop certificate renewal, so no flag allows it.
    if rtype == "cloudflare_record" and kind in ("delete", "replace", "forget"):
        with_certificate = roles and roles[0] == ("validation", True) and kind == "delete" \
            and index["edge_certificate_deleted"]
        if change.get("before") is None or (roles[0][0] != "cname" and not with_certificate):
            problems.append("only the hostname's CNAME record may be deleted, replaced or forgotten")
    return problems, unchecked, role, for_site


def edge_index(changes, prefix):
    """What check_settings compares with: our API, routes, bucket, web ACL and distribution, as they will be."""
    found = {"api": set(), "routes": set(), "site": set(), "acls": set(), "distributions": set(), "new": set()}
    wanted = {"aws_apigatewayv2_api": ("name", "id", "api"),
              BUCKET: ("bucket_prefix", "bucket_regional_domain_name", "site"),
              ROUTE: (None, "route_key", "routes"), WEB_ACL: ("name", "arn", "acls"),
              DISTRIBUTION: (None, "arn", "distributions")}
    for item in changes:
        change, rtype = item["change"], item.get("type")
        after = change.get("after")
        if item.get("mode") != "managed" or rtype not in wanted or not isinstance(after, dict):
            continue
        name, attr, group = wanted[rtype]
        if name and not str(after.get(name)).startswith(prefix):
            continue
        actions = change.get("actions")
        if isinstance(actions, list) and "create" in actions:
            found["new"].add(rtype)
        value = after.get(attr)
        if isinstance(value, str) and value and not hidden(change, "after", attr):
            found[group].add(f"{value}.execute-api.eu-west-1.amazonaws.com" if group == "api" else value)
    return found


def pick(value, *path):
    """Every value at the end of path, going into lists on the way. Absent and null ones are left out."""
    values = [value]
    for key in path:
        found = [v.get(key) for v in values if isinstance(v, dict)]
        values = [v for f in found for v in (f if isinstance(f, list) else [f]) if v is not None]
    return values


def whole(value, low, high):
    """Whether value is a whole number in the range. JSON's true and false are not numbers."""
    return type(value) is int and low <= value <= high


def blocks(value, *path):
    """The same for nested blocks: only the objects."""
    return [v for v in pick(value, *path) if isinstance(v, dict)]


def check_distribution(change, kind, index):
    after, problems = change["after"], []
    if hidden(change, "after", "logging_config") or after.get("logging_config") not in (None, []):
        problems.append("logging_config must be known and empty")
    if hidden(change, "after", "web_acl_id"):
        if kind not in ("create", "replace") and WEB_ACL not in index["new"]:
            problems.append("web_acl_id is not known")
    elif after.get("web_acl_id") not in index["acls"]:
        problems.append("web_acl_id is not our web ACL in this plan")

    ids = {"api": [], "site": []}
    hosts, names = (configured(change, "after", attr, "origin") for attr in ("domain_name", "origin_id"))
    for (host, later), (name, unnamed) in zip(hosts, names):
        if later and BUCKET in index["new"]:
            ids["site"].append(name)
        elif not later and not unnamed:
            for group in ids:
                if host in index[group]:
                    ids[group].append(name)
    if len(hosts) != 2 or [len(found) for found in ids.values()] != [1, 1]:
        problems.append("the origins are not exactly our API's default address and our site bucket")

    api_paths = []
    for block in ("default_cache_behavior", "ordered_cache_behavior"):
        columns = [configured(change, "after", attr, block)
                   for attr in ("path_pattern", "target_origin_id", "cache_policy_id", "realtime_log_config_arn")]
        for (path, _), (target, _), (policy, later), (log, unsure) in zip(*columns):
            if unsure or log not in (None, ""):
                problems.append("realtime_log_config_arn must be known and empty")
            if target in ids["api"] or str(path).startswith("/v1"):
                api_paths.append((path, target in ids["api"]))
                if later or policy != CACHING_DISABLED:
                    problems.append("a cache behaviour of the API does not use CachingDisabled")
    if api_paths != [("/v1/*", True)]:
        problems.append("the API must have exactly one cache behaviour, /v1/*")
    if len(pick(after, "ordered_cache_behavior")) != 1:
        problems.append("there must be exactly one ordered cache behaviour")
    return problems + check_transport(change, index)


def check_transport(change, index):
    """How the distribution talks to viewers and to the API. A value not known yet is missing, so it fails."""
    after, problems = change["after"], []
    if after.get("is_ipv6_enabled") is not False or hidden(change, "after", "is_ipv6_enabled"):
        problems.append("is_ipv6_enabled must be known and false")
    if after.get("origin_group") not in (None, []) or hidden(change, "after", "origin_group"):
        problems.append("there must be no origin group")
    for origin in blocks(after, "origin"):
        if origin.get("domain_name") not in index["api"]:
            continue
        settings = blocks(origin, "custom_origin_config")
        if [(c.get("origin_protocol_policy"), c.get("origin_ssl_protocols")) for c in settings] \
                != [("https-only", ["TLSv1.2"])]:
            problems.append("the API's origin must be https-only with TLSv1.2")
        if pick(origin, "custom_header", "name").count("X-Origin-Verify") != 1 \
                or "" in pick(origin, "custom_header", "value"):
            problems.append("the API's origin must have the origin check's header")
    for block in ("default_cache_behavior", "ordered_cache_behavior"):
        if any(policy not in ("https-only", "redirect-to-https")
               for policy, _ in configured(change, "after", "viewer_protocol_policy", block)):
            problems.append("viewer_protocol_policy must be https-only or redirect-to-https")
        if any(later or found not in (None, [])
               for found, later in configured(change, "after", "lambda_function_association", block)):
            problems.append("a cache behaviour must have no Lambda function")
    errors = blocks(after, "custom_error_response")
    if not CACHED_ERRORS <= {e.get("error_code") for e in errors} \
            or not all(whole(e.get("error_caching_min_ttl"), 0, 0) for e in errors):
        problems.append("error_caching_min_ttl must be 0 for every error that CloudFront caches")
    return problems


def limits_sign_in(rule):
    """Whether a web ACL rule blocks by address and counts exactly the sign-in calls."""
    rates = blocks(rule, "statement", "rate_based_statement")
    actions = [sorted(k for k, v in action.items() if v) for action in blocks(rule, "action")]
    if len(rates) != 1 or actions != [["block"]]:
        return False
    rate = rates[0]
    if rate.get("aggregate_key_type") != "IP" or not whole(rate.get("evaluation_window_sec"), 300, 300) \
            or not whole(rate.get("limit"), 10, 10000):
        return False
    found = []
    for term in pick(rate, "scope_down_statement", "and_statement", "statement"):
        matches = blocks(term, "byte_match_statement")
        matches += blocks(term, "or_statement", "statement", "byte_match_statement")
        field = "method" if all(pick(m, "field_to_match", "method") for m in matches) else \
            "path" if all(pick(m, "field_to_match", "uri_path") for m in matches) else None
        for match in matches:
            steps = {t.get("priority"): t.get("type") for t in blocks(match, "text_transformation")}
            if match.get("positional_constraint") != "EXACTLY" or not all(type(p) is int for p in steps) \
                    or [steps[p] for p in sorted(steps)] != TRANSFORMATIONS.get(field):
                return False
        found.append((field, {m.get("search_string") for m in matches}))
    return len(found) == 2 and ("method", {"POST"}) in found and ("path", SIGN_IN_PATHS) in found


def check_web_acl(change):
    after, problems = change["after"], []
    if any(hidden(change, "after", attr) for attr in ("rule", "visibility_config")):
        return ["rule and visibility_config must be known"]
    rules = pick(after, "rule")
    if any(pick(level, "visibility_config", "sampled_requests_enabled") != [False] for level in [after, *rules]):
        problems.append("sampled_requests_enabled must be false at every level")
    if after.get("scope") != "CLOUDFRONT" or hidden(change, "after", "scope"):
        problems.append("scope must be known and CLOUDFRONT")
    if len(rules) != 1 or not limits_sign_in(rules[0]):
        problems.append("the only rule must be the blocking rate rule on exactly the sign-in calls")
    return problems


def check_bucket_policy(change, kind, index):
    if hidden(change, "after", "policy"):
        new = kind in ("create", "replace") or index["new"] & {BUCKET, DISTRIBUTION}
        return [] if new else ["policy is not known"]
    wrong = ["the policy allows more than our CloudFront distribution, named by its ARN"]
    try:
        statements = json.loads(change["after"].get("policy"), object_pairs_hook=unique)["Statement"]
        for statement in statements if isinstance(statements, list) else [statements]:
            if statement["Effect"] == "Deny":
                continue
            condition = statement["Condition"]["StringEquals"]
            sources = [v for k, v in condition.items() if k.lower() == "aws:sourcearn"]
            if statement["Effect"] != "Allow" or statement["Principal"] != {"Service": "cloudfront.amazonaws.com"} \
                    or len(sources) != 1 or sources[0] not in index["distributions"] \
                    or statement["Action"] not in ("s3:GetObject", ["s3:GetObject"]):
                return wrong
    except (ValueError, TypeError, KeyError, AttributeError, RecursionError, Unusable):
        return wrong
    return []


def check_stage(change):
    """The API stage: what an access log may hold, and the throttles of the sign-in routes."""
    problems = []
    # A value not known yet is missing, so it fails. AWS's own fields of a new route may be unknown.
    rows = [r for r in blocks(change["after"], "route_settings") if r.get("route_key") in THROTTLED]
    if sorted(r["route_key"] for r in rows) != sorted(THROTTLED) \
            or not all(whole(r.get("throttling_rate_limit"), 1, MAX_RATE)
                       and whole(r.get("throttling_burst_limit"), 1, MAX_BURST) for r in rows):
        problems.append("each sign-in route must have its own throttle, in whole numbers within the module's limits")
    if not pick(change["after"], "access_log_settings"):
        if hidden(change, "after", "access_log_settings"):
            problems.append("access_log_settings must be known")
        return problems
    for text, later in configured(change, "after", "format", "access_log_settings"):
        try:
            fields = None if later else json.loads(text, object_pairs_hook=unique)
        except (ValueError, TypeError, RecursionError, Unusable):
            fields = None
        if fields != ACCESS_LOG:
            problems.append("the access log format is not exactly the field list in modules/service/api.tf")
    return problems


def check_route(change, kind, index):
    """No route goes, or becomes another, except the old sign-in route once the new ones are in the plan."""
    before, after = change.get("before"), change.get("after")
    if kind not in ("update", "delete", "replace", "forget") or not isinstance(before, dict):
        return []
    key = before.get("route_key")
    if kind == "update" and isinstance(after, dict) and after.get("route_key") == key:
        return []
    if kind == "delete" and key == OLD_ROUTE and THROTTLED <= index["routes"]:
        return []
    return ["only the old sign-in route may be removed, with the five new ones in the plan"]


def check_settings(change, kind, rtype, index):
    """Return the problems with the new settings of the parts that face the internet."""
    if rtype == STAGE:
        return check_stage(change)
    if rtype == DISTRIBUTION:
        return check_distribution(change, kind, index)
    if rtype == WEB_ACL:
        return check_web_acl(change)
    if rtype == BUCKET_POLICY:
        return check_bucket_policy(change, kind, index)
    if rtype == PUBLIC_ACCESS:
        flags = ("block_public_acls", "block_public_policy", "ignore_public_acls", "restrict_public_buckets")
        return [f"{flag} must be known and true" for flag in flags
                if change["after"].get(flag) is not True or hidden(change, "after", flag)]
    return []


def variables(change, side):
    """The (values, unknown marks) of a function's environment on one side; None for values that are not known."""
    values = change.get(side)
    if not isinstance(values, dict):
        return {}, {}
    rows = configured(change, side, "variables", "environment")
    marks = change.get("after_unknown") if side == "after" else None
    environment = marks.get("environment") if isinstance(marks, dict) else None
    marks = pick({"environment": environment}, "environment", "variables")
    if environment is True or marks[:1] == [True] or (not rows and hidden(change, side, "environment")):
        return None, {}
    found = rows[0][0] if rows else None
    return found if isinstance(found, dict) else {}, marks[0] if marks and isinstance(marks[0], dict) else {}


def lock_level(values):
    """The strength of the origin check in a known environment, or None if it could not work."""
    mode = values.get("ORIGIN_LOCK_MODE") or "off"
    return LOCK_MODES.index(mode) if mode in LOCK_MODES else None


def lowers_lock(change, kind):
    """Whether the origin check is on and is set lower: None, "allowable" (with the flag) or "never"."""
    before, _ = variables(change, "before")
    after, unknown = variables(change, "after")
    old = lock_level(before)
    old = len(LOCK_MODES) - 1 if old is None else old
    if not old:
        return None
    if not isinstance(change.get("after"), dict) or after is None or unknown.get("ORIGIN_LOCK_MODE"):
        return "never"
    new = lock_level(after)
    if new is None or (new and not (after.get("ORIGIN_SECRET") or unknown.get("ORIGIN_SECRET"))):
        return "never"
    return None if new >= old else "allowable" if kind == "update" else "never"


def changed_keys(before, after, unknown):
    """The names, never the values, of what differs. A name that is not a plain identifier is hidden."""
    keys = {k for k in {*before, *after} if before.get(k) != after.get(k)}
    keys |= {k for k, v in unknown.items() if has_unknown(v)}
    return ", ".join(sorted({k if re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]{0,63}", k) else "[*]" for k in keys}))


def list_changes(change, rtype):
    """Return what to list as not checked for a resource that is made, changed or imported. Names only, no values."""
    before, after, unknown = change.get("before"), change.get("after"), change.get("after_unknown")
    if not isinstance(after, dict) or (rtype not in LISTED and rtype != FUNCTION):
        return []
    unknown = unknown if isinstance(unknown, dict) else {}
    fresh = not isinstance(before, dict) or change.get("importing") is not None
    word = "set" if fresh else "changed"
    if rtype in LISTED:
        # Of a new resource only what is given: AWS fills in the rest.
        names = changed_keys({}, {k: v for k, v in after.items() if v not in (None, "", [], {})}, {}) if fresh \
            else changed_keys(before, after, unknown)
        return [f"{word}: {names}"] if names else []
    notes = []
    old, (new, marks) = {} if fresh else variables(change, "before")[0], variables(change, "after")
    if new is None:
        notes.append("environment variables are known only after apply")
    elif changed_keys(old, new, marks):
        notes.append(f"environment variables {word}: {changed_keys(old, new, marks)}")
    code = "source_code_hash"
    if hidden(change, "after", code):
        notes.append(f"{code} is known only after apply")
    elif after.get(code) != (None if fresh else before.get(code)):
        notes.append(f"{code} {word}")
    return notes


def check(plan, project, environment, allowed, domain=None, site=None, lower_lock=False):
    """Return (lines to print, passed)."""
    groups = {name: [] for name in ("create", "update", "delete", "replace", "import", "forget")}
    unchecked, problems, used, data_sources = [], [], set(), 0
    records, domain_changes, site_changes, mappings = [], 0, 0, 0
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
    edge, lowered = edge_index(changes, f"{project}-{environment}-"), 0
    index = domain_index(changes, domain, site, f"{project}-{environment}-") if domain else None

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
        lowers = lowers_lock(change, kind) if rtype == FUNCTION else None
        if lowers == "never":
            problems.append(f"{shown}: the origin check may only be updated to a valid mode")
        elif lowers:
            lowered += 1
            if not lower_lock:
                problems.append(f"{shown}: turning the origin check down or off needs --allow-lower-origin-lock")
        if rtype == ROUTE:
            problems += [f"{shown}: {p}" for p in check_route(change, kind, edge)]
        if isinstance(after, dict):
            problems += [f"{shown}: {p}" for p in check_settings(change, kind, rtype, edge)]
        unchecked += [f"{shown}: {note}" for note in list_changes(change, rtype)]
        if rtype == BUCKET_POLICY and isinstance(after, dict) and hidden(change, "after", "policy"):
            unchecked.append(f"{shown}: policy is known only after apply")
        if rtype == "aws_kms_key" and isinstance(after, dict) \
                and (after.get("is_enabled") is False or hidden(change, "after", "is_enabled")):
            problems.append(f"{shown}: a KMS key must not be disabled")
        if rtype == SUBSCRIPTION and isinstance(after, dict) \
                and (after.get("plan_tier") != "FREE" or hidden(change, "after", "plan_tier")):
            problems.append(f"{shown}: the pricing plan must be FREE")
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
            wrong, unsure, role, for_site = check_domain(change, kind, rtype, domain, site, zones, index)
            site_changes += for_site
            problems += [f"{shown}: {w}" for w in wrong]
            unchecked += [f"{shown}: {u}" for u in unsure]
            records += [(role, for_site)] if role else []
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
    if site and not site_changes:
        problems.append("--allow-site matches no change in the plan")
    if lowered > 1:
        problems.append("the origin check of more than one function is turned down")
    if lower_lock and not lowered:
        problems.append("--allow-lower-origin-lock matches no change in the plan")
    for role, label in (("cname", "CNAME"), ("validation", "validation")):
        if any(records.count((role, for_site)) > 1 for for_site in (False, True)):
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
    parser.add_argument("--allow-site", action="append", default=[], type=domain_argument, metavar="HOSTNAME")
    parser.add_argument("--allow-lower-origin-lock", action="store_true")
    parser.add_argument("file", nargs="?", default="-")
    args = parser.parse_args(argv)
    if len(args.allow_domain) > 1:
        parser.error("--allow-domain may be given only once")
    if len(args.allow_site) > 1 or (args.allow_site and args.allow_site == args.allow_domain) \
            or (args.allow_site and not args.allow_domain):
        parser.error("--allow-site may be given only once, with --allow-domain and another name")
    try:
        if args.file == "-":
            data = sys.stdin.buffer.read()
        else:
            with open(args.file, "rb") as handle:
                data = handle.read()
        domain, site = (names[0] if names else None for names in (args.allow_domain, args.allow_site))
        lines, passed = check(load(data), args.project, args.environment, args.allow_delete, domain, site,
                              args.allow_lower_origin_lock)
    except Exception as error:  # a traceback could quote the plan
        reason = str(error) if isinstance(error, Unusable) else f"cannot read the input ({type(error).__name__})"
        print(f"error: {reason}", file=sys.stderr)
        print("REFUSED")
        return 2
    print("\n".join(lines))
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
