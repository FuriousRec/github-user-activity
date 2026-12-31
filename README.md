# GitHub User Activity CLI

A Java command-line tool that fetches a GitHub user's recent public activity and public repositories using the GitHub REST API.

This project was built as a backend/CLI practice project with Maven, Java's `HttpClient`, and Jackson for JSON parsing.

## Features

- Fetches all available recent public GitHub events for a username, following pagination and deduplicating by event ID
- Lists public repositories using GitHub's server-provided pagination links and deduplicates shifted pages
- Formats common event types like pushes, stars, forks, issues, pull requests, created refs, deleted refs, and issue/pull-request conversation comments
- Handles missing users and distinguishes rate-limited responses from ordinary `403 Forbidden` errors
- Validates usernames before making requests
- Bounds each HTTP request to 30 seconds, with a 10-second connection timeout
- Supports optional authenticated requests through a non-logged `GITHUB_TOKEN` environment variable
- Displays fetched activity even if repository loading times out, fails, or returns malformed data

## Tech Stack

- Java 21
- Maven
- GitHub REST API
- Jackson Databind

## Run

```bash
mvn compile
mvn exec:java "-Dexec.mainClass=Main" "-Dexec.args=<username>"
```

Example:

```bash
mvn exec:java "-Dexec.mainClass=Main" "-Dexec.args=FuriousRec"
```

For authenticated requests, set a token in the environment instead of passing it
as a command-line argument:

```bash
export GITHUB_TOKEN='your-token'
mvn exec:java "-Dexec.mainClass=Main" "-Dexec.args=FuriousRec"
```

The token is sent only in the `Authorization` header. The CLI does not print it.
Public-only use remains the default when the variable is absent or blank.

## Example Output

```text
GitHub username: FuriousRec
Response status code: 200

Public repositories:
- Algorithms-And-Data-Structure
- imperial-dominion-bot
- qr-decomposition-java
Total public repositories: 3

Recent public activity is available.
Number of recent events: 4
2026-08-03T20:55:04Z | Pushed commits to FuriousRec/imperial-dominion-bot on branch main
```

## Reliability and testing

Provide exactly one username. Invalid characters, repeated hyphens, and names longer
than 39 characters are rejected before any network request. Surrounding whitespace
is trimmed. A syntactically valid name may still refer to a nonexistent user.

Both activity and repository requests use the same headers, pinned GitHub API
version, optional bearer token, and timeout policy. Pagination follows GitHub's
`Link: rel="next"` response instead of guessing from page length. Link parameters
may appear before or after `rel`, with quoted metadata or an unquoted relation;
quoted commas and semicolons do not create extra relations. Activity requests
ask for 100 events per page and deduplicate by GitHub event ID so a feed shift between
page requests cannot produce repeated output. Every request and pagination link is
restricted to the trusted `https://api.github.com` origin before an optional token
can be attached.
Repository pages are likewise deduplicated by stable repository ID, while entries
without IDs remain visible instead of being silently discarded.
A `429` response is always treated as rate limiting. A `403` is treated as rate limiting only when GitHub reports exhausted quota or a retry delay, avoiding misleading advice for ordinary permission failures. Rate-limit responses include the server's retry delay or UTC reset time when GitHub
provides it through numeric or RFC 1123 date-form `Retry-After`, or through
`X-RateLimit-Reset`. Reset epoch seconds must also fit Java's timestamp range;
malformed or out-of-range reset values fall back to generic retry guidance.
Valid `Retry-After` values retain priority. The CLI reports this guidance
but does not sleep or retry automatically. A timed-out request prints a friendly error.
The timeout applies to each request, not the total duration of a paginated repository scan.
Repository transport, JSON and pagination-link errors are reported for that section;
the already-fetched activity response is still processed. An interrupted request
cancels the run instead of continuing. Incomplete repository scans do not print a
complete repository total.

Run the offline regression checks with Java 21 and a POSIX shell (Git Bash on Windows):

```bash
sh scripts/test-offline.sh
```

These checks need no GitHub credentials, network access, Maven or downloaded libraries.
They cover username boundaries and invalid input, connection timeout configuration,
request headers/timeouts for both API routes, trusted-origin enforcement, safe
`Link` pagination, optional token validation and header injection, and rate-limit
versus ordinary-forbidden status/header handling. They do not simulate a live network timeout.
GitHub Actions compiles the full application and runs the offline checks on pushes and PRs.

## Event formatting tests

Run `mvn test` to execute the JUnit formatter and activity-page aggregation tests
(Maven downloads dependencies on the first run). They use local JSON fixtures and
do not call GitHub. The activity tests verify stable ordering, overlapping-page
deduplication, missing-ID preservation, and rejection of malformed page responses.
The existing dependency-free request-policy checks still run with
`sh scripts/test-offline.sh`. CI runs both suites.
Scripted HTTP-client tests also cover repository network failures and timeouts,
malformed later pages, blocked untrusted links, activity pagination, request policy,
and interruption without making live network requests.

Pull requests use the payload's top-level number, with a fallback to the nested
pull-request object. An explicit `merged` action is displayed as “Merged”.
A `closed` action is also displayed as “Merged” when the nested `merged` flag is
true; without that evidence it stays “Closed”. Branch formatting removes only
the leading `refs/heads/` prefix and preserves the rest of the branch name.

Payload reference: [GitHub event types](https://docs.github.com/en/rest/using-the-rest-api/github-event-types).

When a later activity page fails, already fetched events remain visible with
`Number of fetched events (incomplete)` rather than a complete event total.
The CLI reports the timeout, malformed response, HTTP failure or rejected
pagination link, and retains deduplication across successful pages. A failed
initial parse does not claim the user has no activity. Interruption cancels the
run instead of rendering partial activity. Scripted HTTP tests cover these
cases without network requests or real credentials.

Comment activity distinguishes creation, editing and deletion, identifies issue or
pull-request conversations, and includes the target number when available.
