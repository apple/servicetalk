# AGENTS.md

Guidance for changes under `.github/`, in addition to the root `AGENTS.md`.

## Verify workflow changes

Run these from the repository root before you claim a change is finished:

```shell
actionlint                    # workflow syntax, expressions, and shell in `run:` steps
zizmor .github/workflows      # security issues in workflows
shellcheck scripts/<name>.sh  # scripts that workflows call, if you change them
```

`actionlint` runs `shellcheck` on `run:` steps when it is installed. Install
all three with `brew install actionlint shellcheck zizmor`. A clean run
reports no findings.

## Conventions

- The default JDK lives in `/.java-version`. Gradle, snapshots, releases, and
  one-off jobs use it. Don't hardcode that version in a workflow: use
  `java-version-file: .java-version`, or read the file into an env variable when
  a job needs two JDKs. The one exception is the one-off matrix entries
  (`default_java: true` in `ci-prb.yml`, and their copies in
  `ci-prb-reports.yml`), because job names can't read files. `ci-prb.yml` fails
  if they don't match `.java-version`.
- Pin every action to a full commit SHA with a version comment
  (`uses: owner/action@<sha> # v1.2.3`). Dependabot keeps them up to date.
- The `ci-prb.yml` and `ci-prb-reports.yml` matrices must stay in sync: the
  reports job finds test results by matrix values.
- Set `persist-credentials: false` on every `actions/checkout`. No workflow
  needs the token after checkout.
- Don't enable caching in jobs that publish (`ci-release.yml`,
  `ci-snapshot.yml`). Other jobs can write that cache.
