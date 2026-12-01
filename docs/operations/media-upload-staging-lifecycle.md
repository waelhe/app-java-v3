# Media upload staging lifecycle

The media API signs PUT requests only for `media-upload-staging/<uuid>`. After
HEAD verification, the application copies the object to its permanent
`listings/`, `posts/`, `products/`, or `review-media/` key and deletes all
known versions of the staging key. The published key is never a presigned PUT
destination.

The post-confirm staging-key deletion is a best-effort post-commit attempt,
not a guarantee: a `deleteObjects` failure there logs a warning while the
confirmation still succeeds (the app never fails a committed upload on
cleanup). The enabled one-day expiration rule on the staging prefix is the
authoritative recovery path for any staging copy that survives a failed
cleanup — the rule is required below precisely because the explicit delete
may not have happened.

This separation is necessary because a presigned URL is a bearer capability:
Amazon S3 checks expiry when the HTTP request starts, and an upload already in
progress can finish after the URL expiry. Therefore a late PUT must be confined
to the staging prefix and removed by the bucket lifecycle, rather than being
able to recreate a published object after account erasure.

## Required bucket rule

Apply an enabled one-day expiration rule to the exact prefix
`media-upload-staging/` before deploying the application migration/code.

- For Amazon S3, use
  `deploy/storage/aws-media-upload-staging-lifecycle.json`. Expire current
  versions after one day, abort incomplete multipart uploads, expire
  noncurrent versions, and remove expired delete markers. Object Lock/legal
  holds may prevent permanent deletion; the staging prefix must not inherit a
  retention lock.
  **Eligibility is not removal (round 9, 2026-12-01):** on a versioned bucket
  the one-day expiration of the CURRENT version adds a DELETE MARKER first;
  the noncurrent version it leaves behind then enters its OWN noncurrent-version
  expiration countdown, and the expired-delete-marker cleanup removes the marker
  only after the noncurrent versions themselves expire. S3 also rounds each
  object's expiry time up to the NEXT MIDNIGHT UTC and may execute the removal
  later. Passage of one calendar day is therefore NEVER proof that the staged
  version is actually gone — verification must use the provider's own read
  (version listing), not the calendar.
- For Cloudflare R2, use
  `deploy/storage/r2-media-upload-staging-lifecycle.json`. R2 documents prefix
  filtering and object expiration and typically removes objects within 24
  hours of their `x-amz-expiration` time. R2's S3 compatibility matrix lists
  `CopyObject` and bucket lifecycle configuration as implemented, but bucket
  versioning operations as unimplemented.
  The attached file carries the **S3 `PutBucketLifecycleConfiguration` body**
  (`Rules`/`Expiration`) for the S3-compatible API endpoint: apply it with
  that API. `npx wrangler r2 bucket lifecycle set --file` expects the
  Cloudflare REST rule body (lowercase `rules` with fields such as
  `deleteObjectsTransition`) and does not convert an S3-formatted file —
  feeding it this file misconfigures the rule set. Applying through either
  surface is fine; matching the file's format to the chosen surface is the
  operator's step.

The lifecycle configuration is bucket-wide configuration, and BOTH apply
surfaces (Cloudflare's Wrangler `lifecycle set` and S3
`PutBucketLifecycleConfiguration`) SET the bucket's ENTIRE rule collection —
applying the attached file AS-IS would DELETE every pre-existing rule on the
bucket (round 11, CodeRabbit 2026-12-01T15:30:50Z — the Iij5 finding: the
file carries the `marketplace-media-upload-staging-expire` rule alone). The
merge is therefore an explicit three-step procedure:

1. **READ the current configuration first** — the provider's own read (R2:
`npx wrangler r2 bucket lifecycle list <bucket>`, or
`GetBucketLifecycleConfiguration`) — and SAVE the answer (the rollback
reference too).
2. **MERGE the provider file's rules into the READ collection — ALL of
   them, repeatable (round 12, CodeRabbit 2026-12-01T17:10:08Z — the
   Ly9y + Ly94 findings):** for EACH rule the attached file carries (the
   AWS file's TWO rules — `marketplace-media-upload-staging-expire` AND
   `marketplace-media-upload-staging-delete-markers`; the R2 file's one),
   apply the idempotent merge: a read rule with the SAME id stays UNCHANGED;
   an existing rule with the same id whose content DIFFERS from the file's
   is UPDATED to the file's shape; a rule whose id is ABSENT is APPENDED
   (AWS requires rule ids to be unique inside one configuration — a blind
   append would send two rules with the same id and the provider rejects
   the whole configuration). Every OTHER pre-existing rule stays VERBATIM
   (id, status, filter, dates). Construct the FULL rule set in one document.
3. **SEND the FULL rule set** — `PutBucketLifecycleConfiguration` (or
`wrangler r2 bucket lifecycle set`) with the merged collection, never the
attached file alone.

R2 lifecycle management requires the `Workers R2 Storage Write` permission group;
the runtime object token is not assumed to have this permission.

## Runtime object-erasure permissions

The application identity that performs account erasure is separate from the
operator identity that configures bucket lifecycle. Do not give the runtime
application lifecycle-configuration write access, R2 bucket-management access,
or Object Lock bypass permissions.

For an AWS S3 bucket whose versioning status is `Enabled` or `Suspended`,
the runtime identity needs these actions:

| IAM action | Resource | Why it is required |
|---|---|---|
| `s3:GetBucketVersioning` | Bucket ARN | Select the safe versioned or unversioned deletion path |
| `s3:ListBucketVersions` | Bucket ARN | Enumerate every exact-key version and delete marker |
| `s3:DeleteObject` | Managed object ARNs | Install the fresh delete marker that makes the key unreadable before enumeration |
| `s3:DeleteObjectVersion` | Managed object ARNs | Permanently remove each data version and old delete marker by its version ID |

The `s3:DeleteObject` permission is required even on a versioned bucket:
it authorizes the key-only DELETE that creates the protective marker. It is
not interchangeable with `s3:DeleteObjectVersion`. If marker creation,
version listing, or version deletion is denied, account erasure fails closed
and the database row remains `PURGE_PENDING`; do not respond by switching to
a key-only fallback or by granting `s3:BypassGovernanceRetention`.

For an unversioned AWS bucket, the deletion path needs `s3:DeleteObject`
for the managed object keys. The Cloudflare R2 adapter deliberately uses
that unversioned path because R2 does not implement S3 bucket-versioning
operations. Runtime object permissions must not be confused with the
operator-only R2 `Workers R2 Storage Write` permission used to change
lifecycle rules.

Scope object-level grants to the actual media-key namespaces used by the
application, and bucket-level grants to the single configured bucket. Confirm
the complete key inventory before generating a concrete IAM policy; do not
guess a prefix list from this runbook.

Official API references:
- [S3 GetBucketVersioning](https://docs.aws.amazon.com/AmazonS3/latest/API/API_GetBucketVersioning.html)
- [S3 ListObjectVersions](https://docs.aws.amazon.com/AmazonS3/latest/API/API_ListObjectVersions.html)
- [S3 DeleteObject](https://docs.aws.amazon.com/AmazonS3/latest/API/API_DeleteObject.html)
- [S3 DeleteObjects](https://docs.aws.amazon.com/AmazonS3/latest/API/API_DeleteObjects.html)

## Verification

Before accepting a production environment:

1. Read the bucket lifecycle configuration with the provider's documented
   read operation (R2: `npx wrangler r2 bucket lifecycle list <bucket>`, or
   `GetBucketLifecycleConfiguration`).
1a. **Round 11 (the Iij5 companion step): after the merge-and-send above,
   re-read the configuration and verify EVERY pre-existing rule still
   answers present and byte-identical (id, status, filter, dates) — the
   apply surfaces SET the whole collection, and the merge procedure's own
   proof is that the other rules survived it.**
2. Verify an enabled rule whose filter prefix is exactly
   `media-upload-staging/` and whose expiration is one day.
3. For versioned AWS S3, verify noncurrent-version expiration and expired
   delete-marker cleanup too.
4. Verify staging keys are not subject to Object Lock or legal-hold retention.
   On R2 this must ALSO check bucket locks, which the S3 Object Lock surface
   does not reveal: run `npx wrangler r2 bucket lock list <bucket>` and verify
   no lock rule covers the staging prefix — a rule matching
   `media-upload-staging/` OR a prefixless bucket-wide rule blocks both explicit
   deletes and removal by lifecycle rules for the whole retention period
   (developers.cloudflare.com/r2/buckets/bucket-locks: lock rules take
   precedence over lifecycle rules and also block completing uploads that
   started earlier).
   **The FINAL prefixes too (round 9, 2026-12-01):** the same lock check must
   cover the permanent key prefixes — `listings/`, `posts/`, `products/`, and
   `review-media/` — in addition to `media-upload-staging/`. A bucket can
   pass the staging-only check while a lock rule pins the final prefixes:
   account erasure would then refuse the deletion of a subject's published
   objects (AccessDenied), the media row stays `PURGE_PENDING`, and the GDPR
   purge cannot complete. A prefixless (bucket-wide) lock rule covers both
   namespaces at once, so check for rules overlapping ANY of the five prefixes
   — including rules with no prefix at all.
5. Exercise an upload, confirm it, and verify that the staging key disappears
   while the permanent key remains. Then repeat with an account-erasure race:
   the account must remain unreadable, the final key must be deleted, and any
   late staging write must expire through the rule.

The application deliberately does not overwrite bucket lifecycle rules at
startup. Until the provider's live configuration is checked, infrastructure
cleanup is an operational prerequisite rather than a proven production fact.

## Legacy direct PUT URLs

Before the staging rollout, upload URLs addressed the permanent `object_key`
directly. This applied both to rows still in `PENDING_UPLOAD` and to rows
already confirmed as `UPLOADED`: the URL was reusable until expiry and a PUT
could replace the same key after confirmation. V306 therefore preserves that
historical upload destination in `upload_object_key` for every non-`PURGED`
row in both media tables, not only pending uploads.

The signed URL cannot be moved or revoked by a database migration. Its
configured TTL bounds when a new request may START, not when an already-started
PUT must finish: AWS checks URL expiry when the HTTP request begins, and a
transfer begun before expiry may continue after it. Thus TTL expiry alone is
not proof that no in-flight legacy PUT can recreate a permanent key after the
erasure adapter has deleted it. The old direct-upload capability remains an
explicit residual erasure risk until legacy requests are known to have drained
or an owner-approved containment mechanism is in place. No production bucket
rule or upload-drain telemetry is assumed by this application change.

The new staging namespace applies only to URLs issued after the rollout. It
confines reusable and late PUTs to `media-upload-staging/`, so the configured
object-age lifecycle can remove them without making published media keys
writable. Do not treat the new staging rule as revocation of a previously
issued legacy URL.
