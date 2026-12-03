package superagent.android.permission

/**
 * The fixture of the wire of the permission sync.
 *
 * The fixture is the one both sides of the protocol use: the control plane writes the
 * canonical form of a change with `canonicalPermissionChange` and signs it with
 * `signPermissionChange`, and this device writes the same bytes and signs them the same
 * way. A change of the wire that is signed by one side and read by the other is only the
 * same change when the canonical form is the same, so the expected form is written down
 * here and both sides are checked against it.
 *
 * The JavaScript side reproduces the fixture with the same values:
 *
 * ```ts
 * const record = {
 *   schemaVersion: 1,
 *   changeId: 'psc-1a2b3c4d5e6f708192a3b4c5d6e7f809',
 *   originDeviceId: 'phone',
 *   installationEpoch: 'install-one',
 *   deviceSeq: 3,
 *   baseRevision: 7,
 *   operation: 'expand',
 *   scope: { kind: 'canonical', controlSessionId: 'worker-1' },
 *   capability: 'tool',
 *   resourceScope: ['mcp__x__y'],
 *   userActionEvidence: { type: 'ui_interaction_session' },
 *   createdAt: '2026-01-01T00:00:00.000Z',
 *   syncStatus: 'applied_local_pending_sync',
 * }
 * canonicalPermissionChange(record) === PermissionSyncFixture.CANONICAL
 * signPermissionChange(deriveDeviceAuthKey('phone-credential'), record)
 * ```
 */
internal object PermissionSyncFixture {

    /** The credential of the device of the fixture. */
    const val CREDENTIAL = "phone-credential"

    /** The node of the device of the fixture. */
    const val NODE_ID = "phone"

    /** The installation epoch of the device of the fixture. */
    const val EPOCH = "install-one"

    /** The change of the fixture. */
    val RECORD = PermissionChangeRecord(
        schemaVersion = 1,
        changeId = "psc-1a2b3c4d5e6f708192a3b4c5d6e7f809",
        originDeviceId = NODE_ID,
        installationEpoch = EPOCH,
        deviceSeq = 3,
        baseRevision = 7,
        previousChangeId = null,
        operation = PermissionOperation.EXPAND,
        scope = PermissionScope.Canonical("worker-1"),
        capability = "tool",
        app = null,
        appGroup = null,
        resourceScope = listOf("mcp__x__y"),
        expiry = null,
        userActionEvidence = PermissionEvidenceType.UI_INTERACTION_SESSION,
        createdAt = "2026-01-01T00:00:00.000Z",
        syncStatus = PermissionClaimedStatus.APPLIED_LOCAL_PENDING_SYNC,
        resolves = null,
    )

    /**
     * The canonical form of the change of the fixture.
     *
     * The form is the fields of the change in the order of the control plane, each of them
     * written as JSON, joined by a newline.
     */
    const val CANONICAL = "1\n" +
        "\"psc-1a2b3c4d5e6f708192a3b4c5d6e7f809\"\n" +
        "\"phone\"\n" +
        "\"install-one\"\n" +
        "3\n" +
        "7\n" +
        "null\n" +
        "\"expand\"\n" +
        "\"canonical\"\n" +
        "null\n" +
        "null\n" +
        "null\n" +
        "null\n" +
        "\"worker-1\"\n" +
        "\"tool\"\n" +
        "null\n" +
        "null\n" +
        "[\"mcp__x__y\"]\n" +
        "null\n" +
        "\"ui_interaction_session\"\n" +
        "\"2026-01-01T00:00:00.000Z\"\n" +
        "\"applied_local_pending_sync\"\n" +
        "null\n" +
        "null"
}
