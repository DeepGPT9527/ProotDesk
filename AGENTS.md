# Git workflow for AI agents

- Maintain two long-lived branches. Use `dev` for daily development, features and fixes. Use a pull request from `dev` to `main` for releases.
- Before editing, run `git status --short --branch` and check the active worktree. If the branch is not `dev`, investigate and obtain explicit user authorization before switching branches.
- When the user requests a push without naming a branch, push only to `dev`.
- Require explicit user authorization before creating or deleting any local or remote branch, including temporary branches such as `fix/*`, `feature/*` and `ci/*`, or creating additional worktrees.
- Require explicit user authorization for direct pushes to `main`, force pushes, history rewrites, and changes to GitHub Actions, branch protection or repository security settings.
- Pass these rules to any subagents, DSH or other automation used for repository work.
