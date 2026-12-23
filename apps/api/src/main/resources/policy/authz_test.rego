package dbforensics.authz_test

import data.dbforensics.authz

human(role) := {"kind": "human", "role": role, "has_org": true}

service(role) := {"kind": "service", "role": role, "has_org": true}

test_viewer_reads if authz.allow with input as {"subject": human("VIEWER"), "action": "incident.read"}

test_viewer_cannot_write if not authz.allow with input as {"subject": human("VIEWER"), "action": "incident.write"}

test_viewer_cannot_read_security if not authz.allow with input as {"subject": human("VIEWER"), "action": "security.read"}

test_auditor_reads_security if authz.allow with input as {"subject": human("AUDITOR"), "action": "security.read"}

test_auditor_cannot_run_replay if not authz.allow with input as {"subject": human("AUDITOR"), "action": "replay.run"}

test_investigator_cannot_manage_members if not authz.allow with input as {"subject": human("INVESTIGATOR"), "action": "members.manage"}

test_admin_manages_members if authz.allow with input as {"subject": human("ORGANISATION_ADMIN"), "action": "members.manage"}

test_service_cannot_approve_sql if not authz.allow with input as {"subject": service("INVESTIGATOR"), "action": "ai.sql.decide"}

test_human_investigator_approves_sql if authz.allow with input as {"subject": human("INVESTIGATOR"), "action": "ai.sql.decide"}

test_service_investigator_creates_incident if authz.allow with input as {"subject": service("INVESTIGATOR"), "action": "incident.write"}

test_no_org_may_create_org if authz.allow with input as {"subject": {"kind": "human", "role": null, "has_org": false}, "action": "org.create"}

test_no_org_cannot_read_instances if not authz.allow with input as {"subject": {"kind": "human", "role": null, "has_org": false}, "action": "instance.read"}

test_member_cannot_create_second_org if not authz.allow with input as {"subject": human("ORGANISATION_ADMIN"), "action": "org.create"}

test_unknown_role_denied if not authz.allow with input as {"subject": human("ROOT"), "action": "instance.read"}

test_unknown_action_denied if not authz.allow with input as {"subject": human("ORGANISATION_ADMIN"), "action": "shell.exec"}

test_missing_input_denied if not authz.allow with input as {}
