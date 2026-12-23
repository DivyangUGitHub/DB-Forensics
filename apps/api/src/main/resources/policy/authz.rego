# DBForensics authorisation policy. The API asks one question per request: may this subject perform this action?
# Tenant scoping (which rows a caller may see) is enforced separately, in every SQL query, by organisation id.
#
# input: {"subject": {"kind": "human" | "service", "role": "<role or null>", "has_org": bool}, "action": "<action>"}
# data:  data.json next to this file (roles, no_org_actions, human_only). The built-in Java engine reads the same file.
package dbforensics.authz

default allow := false

# A signed-in person with no organisation may only list organisations (none) or create one.
allow if {
	input.subject.has_org == false
	input.action in data.no_org_actions
	human_ok
}

allow if {
	input.subject.has_org == true
	input.action in data.roles[input.subject.role]
	human_ok
}

# Some decisions must be made by a person, never by a service account (for example approving AI-suggested SQL).
human_ok if input.subject.kind == "human"

human_ok if not input.action in data.human_only
