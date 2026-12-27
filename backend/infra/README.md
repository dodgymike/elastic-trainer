# Infrastructure

- `modules/service/`: everything one environment needs.
- `envs/dev/`: the `dev` environment.

## Check without AWS

    ./check.sh

It runs `fmt`, `init -backend=false`, `validate` and `test` with fake credentials. It needs Terraform 1.15 and
downloads the provider from the public registry; set `TF_PLUGIN_CACHE_DIR` to keep it between runs.

## Build the functions

From `backend/`. Both builds write `dist/bootstrap`, so zip each one before building the next. `bootstrap` must be at
the root of the zip.

    CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -trimpath -tags lambda.norpc -o dist/bootstrap ./cmd/api
    zip -j dist/api.zip dist/bootstrap
    CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -trimpath -tags lambda.norpc -o dist/bootstrap ./cmd/sweep
    zip -j dist/sweep.zip dist/bootstrap

## Plan and apply

See section 10 of `../DESIGN.md`: save the plan, show it to the owner, and apply only that saved plan after the
owner's yes. Stop if it replaces or destroys the table or a key, or touches anything without the
`elastic-trainer-<env>-` prefix. Afterwards a second plan must show no changes.

Before the first apply, the state bucket must already exist, private and versioned.

In `envs/dev/`, copy `dev.tfvars.example` to `dev.tfvars` and `dev.tfbackend.example` to `dev.tfbackend`, then:

    terraform init -backend-config=dev.tfbackend
    terraform plan -var-file=dev.tfvars -out=dev.tfplan

Both files and the saved plan are ignored by git. Access logs stay off until the owner decides to set
`access_logs_enabled = true`.

Delete `dev.tfplan` after applying, and also once a plan is rejected: it holds the alarm email and the account id.
Keep the zips of every deployed build, because a restore needs them (a rebuild changes `source_code_hash`).

After the first apply:

- Confirm the SNS subscription email, or no alarm is delivered.
- `sweep-missed` may alarm until the first daily run.
- The budget counts nothing until `project` is activated as a cost allocation tag. That is an account-wide setting,
  the owner's decision, and not part of this module. Then check that the budget shows spend. It counts the project
  across all environments.

## Restoring the table

Point-in-time recovery always creates a separate table, so a restore ends by pointing the functions at the copy.
Each apply follows "Plan and apply" above. Use the zips of the deployed build for every plan here, and stop if
`source_code_hash` changes. Keep this order:

1. Stop both functions: set `api_reserved_concurrency = 0` and `sweep_reserved_concurrency = 0` in the tfvars file,
   then plan and apply. Wait at least 5 minutes, because running invocations are not stopped. (With the api limit at
   0, requests raise `api-throttles` and probably `api-5xx`. `sweep-missed` will alarm if this lasts over 26 hours.)
2. Restore the table in use (the active one, which is not always the managed one) to a new name that starts with
   `elastic-trainer-<env>-`.
3. On the copy, set TTL on `expiresAt`, deletion protection and the `project` and `environment` tags. The restore
   call cannot set these. TTL can take about an hour to show as enabled, and the plan in step 5 fails until then.
4. With the tool from task BE-6, on the copy:
   - delete every account that the CURRENT table has a deletion record for or marks as deleting;
   - copy the current table's deletion records in;
   - delete every token family, so that revoked sessions stay revoked and everyone signs in again.

   Finish this step the same day as step 2, because until then the copy holds accounts deleted since the restore
   point. Check that it finished. Only then turn on 7-day point-in-time recovery on the copy; earlier, it would back
   up the deleted accounts.
5. Set `active_table_name` to the copy, keep the limits at 0, and plan. Stop if any table or key is destroyed or
   replaced. Apply after the owner's yes.
6. Remove both limits, plan, apply, then smoke test. If the test fails, set the limits back to 0. Once the limits
   are removed the copy takes new deletions, so never go back to the old table without running step 4 on it first,
   with the copy as the current table (and with recovery on that table turned off before step 4 and on again with
   7 days after it). After setting the limits back to 0 to go back, wait at least 5 minutes again before step 4.
7. Within 7 days of step 1, with the owner's yes, retire the old table, because account deletions no longer reach
   it. If an earlier restore was not finished, retire every older table this way, each within 7 days of its own
   step 1.
   1. In `envs/dev/`, run `terraform state rm module.service.aws_dynamodb_table.main`.
   2. In the tfvars file, set `managed_table_name` to the copy and remove `active_table_name`.
   3. Run `terraform import -var-file=dev.tfvars module.service.aws_dynamodb_table.main <copy name>`.
   4. Plan. It must create, destroy and replace nothing. Apply after the owner's yes.
   5. On the old table, turn point-in-time recovery off first (otherwise deleting it makes AWS keep a backup for 35
      days), then turn deletion protection off, then delete it.

If a restore is abandoned, point the functions back at the old table first (see step 6 if the limits were ever
removed) and remove the limits. Then delete the copy: at once if step 4 has not finished, otherwise within the same
7 days. Turn point-in-time recovery off first, then deletion protection off, then delete it.

Until step 7, keep `active_table_name` in the tfvars file, or the functions go back to the old table. After it, keep
`managed_table_name`.
