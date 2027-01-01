# Custom domain for the API

Gives one environment's HTTP API its own HTTPS address. It makes:

- an ACM certificate for `hostname`, validated by DNS, and an alarm when it has less than 30 days left;
- the certificate's validation record in the Cloudflare zone;
- with `custom_domain_enabled = true`: the API Gateway domain name, its mapping to the API, and the CNAME to it.

With `edge_dns_enabled = true` the CNAME points at CloudFront (`modules/edge`) instead. If `custom_domain_enabled` is
then set to `false`, the API Gateway domain, the certificate and its alarm go, and both DNS records stay: the certificate
of `modules/edge` renews through the same validation record.

It changes nothing else in the zone. Both records are DNS-only, not proxied.

## Caller requirements

- An AWS provider in `eu-west-1`, with `allowed_account_ids` set.
- An empty Cloudflare provider block: `provider "cloudflare" {}`.
- `CLOUDFLARE_API_TOKEN` in the environment, never in a file or a variable. Leave `CLOUDFLARE_API_KEY`,
  `CLOUDFLARE_EMAIL` and `CLOUDFLARE_API_USER_SERVICE_KEY` unset.
- `TF_LOG`, `TF_LOG_CORE` and `TF_LOG_PROVIDER` not set.
- The service module's outputs passed straight in: `api_id` as `api_id`, and `stage_id` as `stage_name`. Also the
  service's alarm topic ARN as `alarm_topic_arn`.
- No `depends_on` on the module block. It can make the zone id unknown at plan time, and the protected validation
  record then blocks the plan.
- The caller's own lock file, with both providers for all four platforms (`linux_amd64`, `linux_arm64`,
  `darwin_amd64`, `darwin_arm64`), and `terraform init -lockfile=readonly`.

## Inputs that change over time

- `custom_domain_enabled` (default `false`): set it to `true` at step 4.
- `disable_execute_api_endpoint`, on the service module, not this one: set it to `true` at step 6. Not with
  `modules/edge`, which needs the default address: skip step 6 then.
- `edge_dns_enabled`, `edge_target`, `edge_validation_option`: see "Putting CloudFront in front" in `../../README.md`.

The other inputs are fixed for an environment.

## Order of work

Every apply and every Cloudflare write needs the owner's yes on the saved plan. Save each plan as a `*.tfplan` file
(git ignores these) and apply only that file. Delete it after applying, and also when it is rejected: it holds account
and zone details.

Before step 2:

- If the zone has CAA records, check that they allow Amazon to issue certificates.
- Tell the owner that the first plan shows the validation record's name and value as "known after apply", and so does
  the CNAME's target in step 4. The module checks the form of the validation record before writing it.

| Step | What to do | How to undo it | Owner's yes |
|---|---|---|---|
| 1 | Before anything here: deploy the service and test it on its default address. | As for any service deploy. | Yes |
| 2 | Apply with `custom_domain_enabled = false`: certificate, validation record, alarm. | See "Undoing step 2". | Yes |
| 3 | The same apply waits until the certificate is issued. If it is still pending when the wait ends, find out why, then plan and apply again. If it failed or timed out, see "Replacing a certificate that was never issued". | Nothing extra to undo. | Yes, for each new plan |
| 4 | Set `custom_domain_enabled = true`: domain, mapping, CNAME. | Set it back to `false`, plan and apply. Undo step 6 first. | Yes |
| 5 | Test over HTTPS on the hostname. | Nothing to undo. | No |
| 6 | Set the service module's `disable_execute_api_endpoint = true`. | Set it back to `false` and apply, BEFORE undoing step 4. | Yes |

ACM only renews a certificate that is in use, so don't leave step 4 undone for months. The expiry alarm only arrives if
the topic's email subscription is confirmed.

## Replacing a certificate that was never issued

Use this if ACM shows the certificate as failed or timed out (after 72 hours), or if it was deleted outside Terraform.
`<name>` is the name of the caller's module block.

1. Fix the cause.
2. Plan the certificate alone. If it is still in the state, also add `-replace=module.<name>.aws_acm_certificate.api[0]`.

       terraform plan -target='module.<name>.aws_acm_certificate.api[0]' -out=certificate.tfplan

3. Apply that saved plan after the owner's yes.
4. Make a normal plan. It must not replace or destroy the validation record. Apply it with the owner's yes.

A timed-out certificate that Terraform no longer tracks stays in ACM. Delete it by hand, with the owner's yes. Don't
remove `prevent_destroy` for any of this.

## Stop and ask the owner

- An apply fails with "already exists". A plan does not report this, and whatever the apply had already created stays
  in the state. Never overwrite the record. If it turns out to be ours (the reply to an earlier write was lost), bring
  it in with a reviewed `terraform import` command, not an `import` block: the import id contains the zone id, which
  must never be committed.
- A plan replaces the certificate, outside "Replacing a certificate that was never issued".
- A plan destroys the validation record, outside "Undoing step 2".
- A plan fails with "Instance cannot be destroyed" (it would replace or destroy the validation record). First check
  the certificate in ACM. If it failed, timed out or is gone, follow "Replacing a certificate that was never issued";
  otherwise stop. Never remove `prevent_destroy`, even though Terraform's message suggests it.
- A plan touches any Cloudflare object besides the two records.

## Undoing step 2

Removing or renaming the module block bypasses `prevent_destroy`. Remove it only for this undo; a rename needs a
`moved` block.

1. Undo steps 6 and 4.
2. In a reviewed change, remove the module block and its outputs from this environment. Leave `prevent_destroy` in the
   module; it doesn't block this. Keep the root's `cloudflare` provider block and the token until the apply is done.
3. Plan. It must destroy exactly the certificate, its waiter, the validation record and the alarm.
4. Apply with the owner's yes.

Never use `terraform destroy` or `terraform plan -destroy` in a root shared with the service.

## Check without AWS

From this directory, with Terraform 1.15. It downloads the providers from the public registry.

    terraform fmt -check -recursive
    terraform init -backend=false -lockfile=readonly
    terraform validate
    env -u CLOUDFLARE_API_TOKEN terraform test
