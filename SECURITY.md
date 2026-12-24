# Security and Public Repository Policy

This repository is public. Do not publish:

- Real database usernames, passwords, JDBC URLs, hostnames, or internal network addresses.
- MCP bearer tokens, API keys, certificates, private keys, or session data.
- Bank/customer records, production-like business data, or confidential project source.
- Proprietary JDBC drivers or dependencies without redistribution approval.

Before each upload, inspect source, configuration, test fixtures, build output, bundled dependencies, and generated reports. Use synthetic data and placeholder connection details only. Report suspected credential exposure immediately and rotate the credential; deleting a file from the latest commit does not remove it from Git history.