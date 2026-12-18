# Repository instructions for Codex

## Git identity for new commits

The repository owner's intended GitHub attribution for future authorized commits is `senavirathne`. Before creating any Git commit in this checkout (including in a fresh Codex Default environment), run the following from the repository root:

```sh
git config --local user.name "senavirathne"
git config --local user.email "82077163+senavirathne@users.noreply.github.com"
git var GIT_AUTHOR_IDENT
git var GIT_COMMITTER_IDENT
```

The email is the account-ID-based GitHub noreply address proposed for the owner; the owner must confirm that it is the exact address in GitHub Settings → Emails before relying on it. Both identity checks must resolve to the intended name and email. If either differs, check relevant overrides (such as `GIT_AUTHOR_NAME`, `GIT_AUTHOR_EMAIL`, `GIT_COMMITTER_NAME`, `GIT_COMMITTER_EMAIL`, and `EMAIL`) and resolve or report the mismatch before committing. Do not expose repository credentials or other environment variables. Use repository-local configuration only; do not change global Git settings or the identity of any other checkout.

For each newly published commit, verify the GitHub commit's author attribution when possible. If the publishing workflow controls the identity separately or verification fails, report that limitation to the owner rather than claiming success. This instruction concerns attribution only; it does not grant permission to push, merge, bypass checks, sign on another person's behalf, or change the authenticated account.

## Preserve Level 1 history

- Apply this identity to future authorized commits only. Do not amend or rewrite existing commits, rebase shared history, or force-push to change attribution.
- Preserve existing Level 1 commit hashes, pinned evidence, tags, and branch references. Do not alter existing project controls or approval, review, verification, or signing requirements.
- Continue following the repository's existing project instructions and any applicable task-specific instructions.
