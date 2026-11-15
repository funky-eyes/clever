# Clever licensing policy — proposed Anti-996 migration

**Status: proposed / blocked for rights verification.** This document accompanies
a draft pull request. It is not proof that a license migration is authorized or
that the project can exclude a particular company.

## Proposed license

For project-owned contributions in new versions, the proposed root
[LICENSE](../LICENSE) uses the upstream 996.ICU **"Anti 996" License
Version 1.0 (Draft)**, sourced from
[996icu/996.ICU LICENSE](https://github.com/996icu/996.ICU/blob/master/LICENSE).
The upstream text is preserved with the copyright line identifying Clever
contributors. The upstream draft requires compliance with applicable labor and
employment laws and disallows inducing employees/contractors to waive protected
labor rights or to refrain from reporting violations.

This is **not** a company blacklist or automatic technical control. Legal
application depends on specific facts, jurisdiction and enforceability. The
draft is not an OSI-approved open-source license; adopting it makes the new
project license non-OSI-open-source. It should not be advertised as Apache-2.0,
OSI-approved, or as preventing every employer with a "996" reputation from use.

## Earlier Apache 2.0 grants and included components

Clever revisions distributed under Apache License 2.0 already carry irrevocable
grants for those versions. A new root license **cannot withdraw those grants**.
The historical full Apache-2.0 text is preserved at
[LICENSES/Apache-2.0.txt](../LICENSES/Apache-2.0.txt) for attribution and
previous-version provenance and packaged byte-identically in JVM/AOT distributions. Its presence **does not** indicate a choice of
Apache-2.0 *or* Anti-996 for newly authored Clever material.

Existing contributions or reused code may require original authors' consent
before they can be distributed under a new license. Third-party dependencies
keep their own grants, notices and restrictions. A project-level license cannot
unilaterally change those grants.

## Explicit blockers before merge and release

1. Verify ownership and relicensing permission for **every** relevant
   pre-existing Clever contribution, including contributions from outside
   maintainers and imported code. Record the authorization, without treating
   Git commit authorship alone as consent.
2. Reconcile the retained Apache-2.0 terms, notices and any source portions
   that cannot be relicensed; do not publish an ambiguous or misleading
   blanket license statement.
3. Align Maven metadata, NOTICE, README translations and distributable
   archives with the effective new license. In particular, coordinate
   language variants of root README added by the separate i18n PR.
4. Review actual third-party dependency grants, redistribution notices and
   compatibility with the chosen license. Apache attribution obligations for
   previously licensed components remain relevant.
5. Build a **new exact-SHA** release candidate and re-run the actual
   source-to-archive LICENSE/NOTICE integrity checks. They only check bytes,
   **not** ownership, labor-law compliance or legal enforceability.

No external ASF PMC vote is applicable. License authority comes from the
relevant copyright holders, not a CI green check or a filename.
