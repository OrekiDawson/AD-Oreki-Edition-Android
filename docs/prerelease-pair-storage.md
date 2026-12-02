# Pre-release pair storage status

The storage primitive is not wired to production publishing. It uses synthetic files
and the local rclone backend in hosted CI. The workflow already gates GitHub delivery
on accepted APK/idsig evidence; OneDrive, Google Drive and local delivery remain NOT RUN.

Before production use, an authorized entry point must verify the exact candidate and
independent signing receipt, provide credentials scoped to the selected channel, and
hold a durable exclusive lease shared by all writers. Fixed paths cannot be updated
atomically as a pair; readers can observe an intermediate mixed pair. Cloud-specific
semantics, duplicate-object handling, timeout recovery and an acceptable reader protocol
must be demonstrated on authorized isolated OneDrive and Google Drive storage before
production use. A failed recovery requires operator intervention; retained old objects
must not be deleted until recovery is confirmed. No remote SHA claim is made without
full content readback. Backups/staging require an approved retention and cleanup policy.

A timed-out operation may still finish remotely; even if recovery reads match, its
receipt is UNCONFIRMED and needs later reconciliation, never RESTORED.

Readers may use read_accepted_pair only with trusted independently verified digests;
it returns captured bytes after both match and rejects mixed pairs. This does not
coordinate writers or force SFTP/cloud clients to follow the protocol.
