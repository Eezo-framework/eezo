# Security policy

## How to report

Use GitHub private vulnerability reporting: open the
[Security tab](https://github.com/Eezo-framework/eezo/security) of the repository, then select
"Report a vulnerability". Do not open a public issue for a vulnerability. There is no email
address.

## Supported versions

Only the latest release gets a security fix, as a new patch. For an older version, upgrade with
`eezo upgrade`.

## What to expect

The maintainers are two volunteers. They try to acknowledge a report in one week. If there is no
reply after one week, write a comment on the same advisory. The sequence is: a private fix, a
release, then a public advisory on GitHub with credit to the reporter. If you want to stay
anonymous, say so in the report.

## Scope

A vulnerability is a defect in eezo that lets an attacker cross an intended security boundary.
These are not vulnerabilities:

- Exhaustion of resources by an unbounded number of valid requests. A disproportionate cost from a
  bounded number of requests is in scope.
- Defects that exist only in the local development tools: `eezo dev`, the reload, the config pane.
- Errors in the code of the application, for example input that the developer passes to
  handwritten SQL.

A report on an example (`blog`, `shop`) is judged case by case.
