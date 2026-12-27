# Infrastructure

- `modules/db_secrets/`: the two database logins in Secrets Manager.
- `modules/service/`: everything else one environment needs, except its own domain.
- `modules/domain/`: certificate, custom domain and DNS, used by `envs/dev/`.
- `envs/dev-secrets/`: the secrets of `dev`, with their own state, so that no plan for the service can touch them.
- `envs/dev/`: the `dev` environment.

The database is PostgreSQL (Aurora), reached through the RDS Data API. Terraform does not create it (see "First
deployment").

## Check without AWS

    ./check.sh

It runs `fmt`, `init -backend=false`, `validate` and `test` with fake credentials. It needs Terraform 1.15 and
downloads the provider from the public registry; set `TF_PLUGIN_CACHE_DIR` to keep it between runs.

## Build the functions

From `backend/`, on a clean commit. It writes `dist/api.zip` and `dist/sweep.zip` and prints their hashes; the same
commit always gives the same zips.

    scripts/build.sh

## Plan and apply

For both `envs/` directories: save the plan, show it to the owner, and apply only that saved plan after the owner's
yes (section 10 of `../DESIGN.md`). Stop if it replaces or destroys a key or a secret, or touches anything without
the `elastic-trainer-<env>-` prefix. The exceptions are the secret versions named in "Rotating a password" and "If
applying the secrets fails, or the state is lost". Another exception is the domain module (`modules/domain`):
its certificate, certificate validation, API Gateway domain name and mapping, and its two DNS records (the
certificate's validation record and the API's CNAME) don't carry the prefix. Afterwards a second plan must show no
changes.

Whenever a plan of `envs/dev/` isn't meant to ship code, use the zips of the deployed build, and stop if
`source_code_hash` changes.

Every plan of `envs/dev/` also needs `CLOUDFLARE_API_TOKEN` in the environment (see `modules/domain/README.md`).
Pass `--allow-domain api.trainer-dev.elasticninja.com` to the checker only when the domain is meant to change.

The person applying needs AWS credentials for the account. A missing read permission leaves an apply half failed. For
`envs/dev-secrets/` the calls are `sts:GetCallerIdentity` and, in Secrets Manager, `GetRandomPassword`, `CreateSecret`,
`TagResource`, `DescribeSecret`, `GetResourcePolicy`, `PutSecretValue` and `ListSecretVersionIds`, plus access to the
state bucket. For `envs/dev/` they need rights, including tagging, for API Gateway, Lambda, IAM (with `iam:PassRole`),
KMS (with `kms:PutKeyPolicy`), CloudWatch, Logs, EventBridge, SNS and Budgets, plus `DescribeSecret` and
`GetResourcePolicy` on the app secret, and access to the state bucket.

In each directory, copy `dev.tfvars.example` to `dev.tfvars` and `dev.tfbackend.example` to `dev.tfbackend`, then:

    terraform init -backend-config=dev.tfbackend
    terraform plan -var-file=dev.tfvars -out=dev.tfplan
    terraform apply dev.tfplan

By default at most 10 API functions and 1 sweep run at once (`api_reserved_concurrency` and
`sweep_reserved_concurrency`). AWS refuses a value that would leave the account too little concurrency for its other
functions.

Both files and the saved plan are ignored by git. Access logs stay off until the owner decides to set
`access_logs_enabled = true`.

Delete `dev.tfplan` after applying, and also once a plan is rejected: it holds the account id, and in `envs/dev/`
the alarm email and the cluster ARN.
Never save `terraform show -json` output of any plan inside the repository.

`../scripts/check-plan.py` looks for these problems, but doesn't replace reading the plan. From `envs/dev/`:

    terraform show -json dev.tfplan | python3 ../../../scripts/check-plan.py --project elastic-trainer --environment dev

Keep the zips of every deployed build, because a restore needs them (a rebuild changes `source_code_hash`).

## First deployment

Before the first apply, the state bucket must already exist, private and versioned. Keep this order:

1. In `envs/dev-secrets/`: init, save a plan, review it, apply.
2. Only after the apply finished without errors and a second plan shows no changes: a person with the cluster's admin
   login creates the database `elastic_trainer_<env>` and the two logins with the usernames and passwords from those
   secrets (`elastic-trainer-<env>-db-owner` and `-db-app`). No password is printed or put on a command line, in a file
   or in a log; set it with a method that hashes it on the client, such as psql's `\password`. Revoke all rights on
   the new database from `PUBLIC` and grant `CONNECT` to the two logins only. The owner login owns only this database,
   the app login only reads and writes rows in the tables, and neither may connect to any other database.
   Set `log_error_verbosity = terse` for both logins, on the logins or in the cluster's parameter group, so that error
   details, which can quote a row, stay out of the log.
3. Check the cluster, here and again before each release. Stop if any of it is not so. From `backend/`, with the
   cluster's ARN in `DB_CLUSTER_ARN`, run this read-only script, which must report every check ok:

       scripts/check-db-cluster.py --database-created YYYY-MM-DD

   The date is the UTC date of step 2, and stays the same after a restore. Manual snapshots and exports from before it
   are not counted. The script covers the region, storage encryption, deletion protection, public access, how long
   backups and CloudWatch logs are kept, and that no manual snapshot, export or AWS Backup plan keeps the data longer.
   A call that is denied counts as a failed check. It needs `DescribeDBClusters`, `DescribeDBInstances`,
   `DescribeDBClusterSnapshots`, `DescribeDBClusterAutomatedBackups` and `DescribeExportTasks` in RDS;
   `DescribeSecurityGroups` and `GetManagedPrefixListEntries` in EC2; `DescribeLogGroups` in Logs; and
   `ListRecoveryPointsByResource`, `ListBackupPlans`, `ListBackupSelections` and `GetBackupSelection` in AWS Backup.

   A person confirms the rest:
   - The inbound rules that the script counts are all needed.
   - No replica, snapshot or backup of the cluster is in another region or account.
   - No restored copy of the cluster remains, and none of such a copy's snapshots, exports or retained backups. The
     script prints how many manual snapshots of other clusters and retained backups of deleted clusters there are.
   - No log group is left from an earlier name of the cluster.
   - No extension that logs statements, such as `pgaudit` or `auto_explain`, is on for this database. (`verify`, in
     step 4, checks the other logging settings.)
   - Neither login can connect to any other database.
   - The cluster's Data API is on.
4. A person runs the schema with the owner login, from `backend/`. It also gives the app login its rights. Run
   `migrate`, then `verify`, which must report every check ok. Repeat `verify` before each release. If the release adds
   a schema file, run both from its commit before the new code is deployed; the deployed code keeps working.
   Deploy the new code within 48 hours of the migration. `migrate` waits at most 3 seconds for a lock; if it ends with
   `55P03`, nothing was changed, so run it again:

       go run ./cmd/dbsetup migrate -cluster-arn CLUSTER_ARN -secret-arn OWNER_SECRET_ARN \
           -database elastic_trainer_<env> -app-login elastic_trainer_<env>_app
       go run ./cmd/dbsetup verify -cluster-arn CLUSTER_ARN -secret-arn OWNER_SECRET_ARN \
           -database elastic_trainer_<env> -app-login elastic_trainer_<env>_app

5. In `envs/dev/`: plan, review, apply.
6. Smoke test. It must reach the database, for example by signing in with the app; `/v1/health` does not.

After the first apply:

- Confirm the SNS subscription email promptly, because it expires. Until then no alarm is delivered.
- `sweep-missed` may alarm until the first daily run.
- Confirm that the sweep's retry setting exists: `aws lambda get-function-event-invoke-config --function-name
  elastic-trainer-<env>-sweep` must show `MaximumRetryAttempts` 0. For an environment from before this setting, do it
  after the apply that adds it.
- The budget counts nothing until `project` is activated as a cost allocation tag. That is an account-wide setting,
  the owner's decision, and not part of this module. Then check that the budget shows spend. It counts the project
  across all environments.

## If the sweep fails because too many accounts are due

The sweep runs daily, so an account or row it removes normally goes within a day of being due. At most 50 inactive
accounts are deleted in a UTC day, by all runs together, those unused longest first. If more are due, the run deletes
what the day allows and still ends as failed. A second run on the same day has only what is left of the 50.

1. `sweep-errors` alarms on any failed run. This is the cause if the sweep's log line has `TooManyInactive` in `reason`;
   `found` is the number of accounts due, `inactive` how many were deleted and `inactiveNotTried` how many were due and
   not tried: those past the day's 50, those past the 200 that one run tries, and any left when the time ran out.
   Expired rows were still removed as usual. Lambda does not repeat a failed run. The next daily run deletes up to 50
   more, and fails too while more than 50 are due.
   An `inactiveFailed` above 0 is another cause: that many accounts could not be deleted, and others were tried in
   their place. A later run tries them again; each day's run starts one place further on among the first 50.
2. Before the next daily run, a person checks the clock and the count. The date in the log and the database's `now()`
   must both be right. Then, with a read-only query, count the rows of `trainer.users` by `last_seen_on`: those more
   than 24 months old must be at most `found` less `inactive`, and be believable, for example a group that signed up
   together.
3. If either is wrong, set `sweep_reserved_concurrency` to 0 (plan and apply as above) until the cause is fixed.
4. If both are right and `inactiveFailed` is 0, nothing needs doing: the daily runs work through the rest. If it is not
   0, find out from the error code in `reason` why those accounts can't be deleted. If the daily runs would take too
   long, the owner decides whether to raise the cap, `MaxInactive` in `internal/deletion/sweep.go`. That is a code
   change and a deploy.

## Rotating a password

1. For the app login only: in `envs/dev/`, note the values of `api_reserved_concurrency` and
   `sweep_reserved_concurrency`, set both to 0, plan, apply, and wait at least 5 minutes. The plan may change only the
   limits. With the limits at 0, `api-throttles` will alarm, `api-5xx` if this lasts 30 minutes, and `sweep-missed`
   from about 2 hours after the stop, depending on the last sweep.
2. In `envs/dev-secrets/`, raise `app_password_version` or `owner_password_version` in the tfvars file and plan. The
   plan must show that secret version replaced and nothing else. Apply.
3. Only after the apply finished without errors and a second plan shows no changes: a person with the cluster's admin
   login sets the login's password to the new value, straight away, because until then the database calls of that
   login fail. No password is printed or put on a command line, in a file or in a log; set it with a method that hashes
   it on the client, such as psql's `\password`.
4. For the app login: put the limits back to their previous values, plan, apply, then run a smoke test that reaches the
   database. The plan may change only the limits. For the owner login: run `dbsetup verify`.

Keep the raised number in the tfvars file: a lower one replaces the password again. The previous value stays in the
secret under `AWSPREVIOUS`.

## If applying the secrets fails, or the state is lost

These steps are for `envs/dev-secrets/`. The steps for a failed apply and a lost state were tested against a fake
server, not AWS, except the one for `errored.tfstate`.

If any recovery plan creates or replaces the app secret's version while the service is live, do step 1 of "Rotating a
password" before applying it, unless the limits are already 0, and steps 3 and 4 after.

- If Terraform leaves `errored.tfstate`, run `terraform state push errored.tfstate` before any new plan, then delete
  the file. This step is not tested.
- After a failed apply, set no database password yet. Make the next plan with `-refresh=false`, apply it, then run a
  normal plan, which must show no changes. That recovery plan may show a secret version as tainted and replaced, as
  "must be replaced" without being tainted, or as created. It may also show secrets being created.

      terraform plan -refresh=false -var-file=dev.tfvars -out=dev.tfplan

- A normal plan right after the failure can hold a password. If one was made, delete it unapplied.
- Never use `-refresh-only`, `import` or `untaint` on a secret version: that can put the password in the state.
- "Instance cannot be destroyed": a secret (not its version) was created but marked tainted. Untaint it, then follow
  the `-refresh=false` steps above. Never remove `prevent_destroy`. For the app secret, use "app":

      terraform untaint 'module.db_secrets.aws_secretsmanager_secret.db["owner"]'

- `ResourceExistsException`: the secret exists but isn't in the state. Import that one secret with its command below,
  then follow the `-refresh=false` steps above. That plan also updates the imported secret in place
  (`recovery_window_in_days`, `force_overwrite_replica_secret`).
- If a password did reach the state, rotate it and delete the old versions of the state object.
- If the state is lost, first bring back the previous version of the state object, and make the first plan with
  `-refresh=false` too. If there is none, import both secrets, by their ARNs, and never the versions:

      terraform import -var-file=dev.tfvars 'module.db_secrets.aws_secretsmanager_secret.db["owner"]' OWNER_SECRET_ARN
      terraform import -var-file=dev.tfvars 'module.db_secrets.aws_secretsmanager_secret.db["app"]' APP_SECRET_ARN

  The next plan updates both secrets in place (`recovery_window_in_days`, `force_overwrite_replica_secret`) and creates
  both versions. It must not replace or destroy a secret. Applying it gives both logins new passwords: do steps 3
  and 4 of "Rotating a password" for both, and skip step 2, because raising the numbers would change them again.
- Don't set `TF_LOG` here, and don't save or share `terraform show -json` output.
- After any provider upgrade, repeat the check with a fake server, including a failure right after the password is
  written.

## Restoring the database

A restore ends by pointing the functions at a new database. Each apply follows "Plan and apply" above. Keep this order:

1. Stop both functions: note the values of `api_reserved_concurrency` and `sweep_reserved_concurrency`, set both to 0
   in the tfvars file, then plan and apply. The plan may change only the limits. Wait at least 5 minutes, because
   running invocations are not stopped. (With the limits at 0, requests raise `api-throttles`, and `api-5xx` if they go
   on for 30 minutes. `sweep-missed` alarms from about 2 hours after the stop, depending on the last sweep.)
2. Restore a copy of the cluster from its backups. The restore point is at most 7 days back, and the copy is in
   eu-west-1 and encrypted. The copy may need its Data API turned on. Set the copy's login passwords to those in the
   current secrets, by the same rule as in "First deployment".
3. On the copy, first run `dbsetup migrate` (as in "First deployment") with the copy's cluster ARN and the database
   name now in use, because the restore point may be older than the last schema change. Then, before anything is taken
   from the copy, with `go run ./cmd/redelete` from `backend/` (read its `-h` first):
   - delete every account in the live database's deletion records;
   - copy those records in;
   - delete every token family, so that revoked sessions stay revoked and everyone signs in again.

   It does all three, and is a dry run without `-delete`. Run it without, with, and again without `-delete`. This step
   is done only when that last run shows 0 for every count of the copy. Copy `-restored-to` from the restore itself,
   run this promptly, and don't use the copy for anything before. If the live deletion records can't be read, stop: the
   copy must not go live.
4. Copy the database from there into a new one named `elastic_trainer_<env>_<suffix>` (lower-case letters, digits and
   `_`), owned by the owner login. Give it the same rights as in the first deployment. Then, before `db_name` is
   switched, run `dbsetup migrate` and then `verify` on it, because the restore point may be older than the last schema
   change. Stream the copy rather than saving a file. If a dump file is needed, keep it on an
   encrypted disk, outside any repository or synced folder, readable only by its owner, and delete it as soon as the
   load is checked.
5. Delete the cluster copy the same day as step 2, without a final snapshot and without keeping its automated backups,
   because it still holds deleted accounts. Check the cluster identifier before deleting.
6. Set `db_name` to the new database, keep the limits at 0, and plan. Only the two functions' settings may change.
   Apply after the owner's yes.
7. Before this step, ask for the owner's yes to drop the old database in step 8. Then put the limits back to their
   previous values, plan, apply, and run a smoke test that reaches the database. If the test fails, set the limits back
   to 0. Once the new database has taken requests, never go back to the old one without first setting the limits to 0,
   waiting 5 minutes, and running step 3 on the old one with the new one as the live database. The time given to the
   `redelete` tool is then when the old database stopped taking requests.
8. Straight after the smoke test passes, drop the old database, the same day: account deletions no longer reach it, so
   its backups would keep deleted data longer than promised. Until it is dropped, going back works as in step 7. Once it
   is gone, going back means a new restore from step 1. From then on, keep `db_name` in the tfvars file, or the
   functions go back to the old database.

If a restore is abandoned, point the functions back at the old database first (see step 7 if the limits were ever put
back) and put the limits back to their previous values. Then delete the cluster copy at once, as in step 5 (check the
identifier, take no final snapshot, keep no automated backups), delete any dump file, and drop any new database the
same day.
