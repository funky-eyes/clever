# Contributing to Clever

A useful first contribution is a reproducible report from a real client. Try
the [Docker quickstart](examples/docker-quickstart/README.md) or the
[OpenAPI inventory example](examples/docker-quickstart/INVENTORY.md).
Both use fictional services and work without a model API key.

## Report a problem

Search [existing issues](https://github.com/funky-eyes/clever/issues) first.
For onboarding or client problems, use the
[trial feedback form](https://github.com/funky-eyes/clever/issues/new?template=trial.yml).
Include the release or commit, your OS and client version, the first step that
failed and what you expected. If it worked, tell us which client and transport
you used. A successful test with one version helps us document that exact pairing.

Use synthetic inputs. Remove passwords, tokens, private URLs, request contents
and customer data from examples and screenshots. Never post sensitive security
reports or credential-bearing configuration in a public issue.

## Send a change

1. Branch from the current `main`. Keep each pull request focused on one problem.
2. Add a regression test for changed behavior. For gateway access control, check
   both a legitimate request and a rejected request, including upstream call counts.
3. Run the relevant checks below. Record the exact command and any untested parts
   in your pull request. For runtime changes, follow [AGENTS.md](AGENTS.md).
4. Keep the four root README translations aligned. If operator behavior changes,
   update the [localized guides](docs/guide/README.md) too.

The Docker example uses Python's standard library. Run these from the repository root.

```sh
python3 -m unittest discover -s scripts/tests -p 'test_docker_*.py'
python3 -m unittest discover -s examples/docker-quickstart -p 'test_smoke.py'
git diff --check
```

For Java changes, use GraalVM JDK 25. Run focused Maven tests, then the
[Native Image static checks](AGENTS.md#everyday-changes--no-native-binary-build).
Routine pull requests do not need a native binary. Check [the license](LICENSE)
before contributing, and identify the source and terms of any third-party material.
