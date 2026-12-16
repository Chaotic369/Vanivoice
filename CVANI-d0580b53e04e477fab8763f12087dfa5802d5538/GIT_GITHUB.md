# Git and GitHub by voice

Say: "clone meow", "what changed", "commit this with message fixed timer", "push it", "create branch test", "run the build workflow", "how is the push going".

- Local git uses JGit (`git/GitCore.kt`); repo actions use the existing `RepoOps`.
- A spoken yes is needed for: first push, force push, hard reset, restore, branch or repo delete, visibility change, zip overwrite, files over 90 MB.
- `.env`, key files and GitHub tokens are never committed.
- Commits are authored as "Vani user <vani@localhost>" unless the repo sets user.email.

## Files and folders in a repo (`git/RepoFiles.kt`)

"read build.gradle", "create folder docs", "write a file notes.md saying ...", "change 12 to 15 in Config.kt", "delete old.txt", "move a.kt to ui/a.kt", "search for TODO", "give me a map of the repo", "read the whole repo".
Actions: list_files, read_file, write_file, append_file, edit_file, delete_file, make_folder, move_file, search_files, repo_map, understand_repo.
A repo that is only on GitHub is cloned first. Edits stay on the phone until commit and push.
Big output is paged: read_file gives `offset=`, understand_repo gives `cursor=`; the model keeps calling until it says Finished.
Folder delete, overwrite by move, and anything outside the repo or inside `.git` are refused or asked first.

## GitHub without a clone (`selfpatch/GitHubRemote.kt`)

remote_list, remote_read, remote_write, remote_edit, remote_delete (one commit each), remote_tree, remote_search, commits, issues, issue_create, issue_comment, issue_close, prs, pr_create, pr_merge, releases, release_create, tags_remote, tag_create, and `github_api` for any other endpoint (GET free; POST, PUT, PATCH, DELETE ask first; only /repos, /user, /search, /users, /orgs, /gists, /notifications).
The token needs the `repo` and `workflow` scopes (`delete_repo` for deleting repos).

## More local git

tag, tags, push_tags, stash, stash_pop, revert, show, log with a count or a path, diff for one path.

Slow jobs (clone, pull, push, fetch, zip) run one at a time and report with job_status. Everything else answers immediately, even while a push is running.

Not included yet: SSH keys, shallow clone (needs JGit 6), rebase, cherry-pick, collaborators, stars, WorkEvents.
