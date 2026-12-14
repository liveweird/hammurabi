package ch.nokillswit.users

import ch.nokillswit.infra.db.containsNormalized
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.applyPaging
import ch.nokillswit.infra.validation.canonicalEmail
import io.ktor.util.AttributeKey
import kotlinx.coroutines.flow.toList
import ch.nokillswit.infra.db.SoftDeletable
import ch.nokillswit.infra.db.active
import ch.nokillswit.infra.db.nowMillis
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.r2dbc.*
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

val UserServiceKey = AttributeKey<UserService>("UserService")

data class UserListFilter(
    val name: String? = null,
    val email: String? = null,
    val role: UserRole? = null,
    /**
     * Feature-flag state filter — the pair travels together (the route 400s a lone half):
     * [feature] names the flag, [featureEnabled] the state to match.
     */
    val feature: Feature? = null,
    val featureEnabled: Boolean? = null,
)

data class UserListResult(
    val items: List<UserResponse>,
    val total: Long,
)

// Deliberately no "role": the wire shape is a set, and a set has no order (the Lettuce rule).
private val SORTABLE_COLUMNS: Map<String, Column<*>> = mapOf(
    "id" to UserService.Users.id,
    "name" to UserService.Users.name,
    "email" to UserService.Users.email,
)

/** The ONE sortable whitelist — the route's `parsePaging` argument derives from the column map
 *  above, so the two can never drift apart (a mismatch used to be a runtime 500). */
val USER_SORT_FIELDS: Set<String> = SORTABLE_COLUMNS.keys

/** The directory's sortable columns: the picker orders by name; `id` is the tiebreaker (and `email` is deliberately not offered). */
private val DIRECTORY_COLUMNS: Map<String, Column<*>> = mapOf(
    "name" to UserService.Users.name,
    "id" to UserService.Users.id,
)

/** The directory's sort whitelist, derived from [DIRECTORY_COLUMNS] so the two cannot drift. */
val DIRECTORY_SORT_FIELDS: Set<String> = DIRECTORY_COLUMNS.keys

data class UserDirectoryResult(
    val items: List<UserDirectoryEntry>,
    val total: Long,
)

class UserService(private val database: R2dbcDatabase) {
    private val records = UserRecords(database)

    object Users : UIntIdTable("users"), SoftDeletable {
        val name = varchar("name", length = 50)
        // Uniqueness is enforced by a partial unique index (active rows only) in migration V1,
        // so a soft-deleted user frees its email. Exposed table defs are query-only (not DDL),
        // so this column carries no `.uniqueIndex()`.
        val email = varchar("email", length = 254)
        val passwordHash = varchar("password_hash", length = 255)
        // Single-column role storage (CHECK in V1); UserRole.USER is the baseline.
        val role = varchar("role", length = 20).default(UserRole.USER.name)
        override val markedAsDeleted = bool("marked_as_deleted").default(false)
        val passwordChangedAt = long("password_changed_at").default(0)
        val credentialRevision = long("credential_revision").default(0)
        // The optional Okta identity (V29): both set or both NULL (a CHECK); unique among ACTIVE accounts (a partial index), so a
        // soft-deleted account frees it. Written only by UserRecords.
        val ssoIssuer = varchar("sso_issuer", MAX_SSO_ISSUER_LENGTH).nullable()
        val ssoSubject = varchar("sso_subject", MAX_SSO_SUBJECT_LENGTH).nullable()
        // Per-user language (V1): sign-in UI language + the language of every email sent
        // to the user. No CHECK — SUPPORTED_LANGUAGES is the whitelist.
        val language = varchar("language", length = 10).default("en")
    }

    // Per-user feature flags (V5) — the DISABLED set; no row = enabled.
    object UserDisabledFeatures : Table("user_disabled_features") {
        val userId = reference("user_id", Users)
        val feature = varchar("feature", length = 30)
        override val primaryKey = PrimaryKey(userId, feature)
    }

    suspend fun create(user: User): UInt = suspendTransaction(database) {
        // Re-checked service-side so direct callers stay guarded (the feature-template rule);
        // the plaintext-password rules can't apply here — only the bcrypt hash arrives.
        validateNameAndEmail(user.name, user.email)
        validateLanguage(user.language)
        val newRecord = Users.insert {
            it[name] = user.name
            it[email] = canonicalEmail(user.email)
            it[passwordHash] = user.passwordHash
            it[role] = user.role.name
            it[language] = user.language
        }
        val id = newRecord[Users.id].value
        // MFA is the one inverted-default flag (opt-in): every new user starts with the
        // disabled row present, mirroring the V5 seed for pre-existing users. All creation
        // paths (admin create, test seeds) funnel through here.
        UserDisabledFeatures.insert {
            it[UserDisabledFeatures.userId] = id
            it[UserDisabledFeatures.feature] = Feature.MFA.name
        }
        id
    }

    suspend fun read(id: UInt): User? = suspendTransaction(database) {
        Users.selectAll()
            .where { (Users.id eq id) and Users.active() }
            .toList()
            .singleOrNull()
            ?.let { records.materialize(it) }
    }

    suspend fun findWithIdByEmail(email: String): Pair<UInt, User>? = suspendTransaction(database) {
        // Stored emails are canonical; folding the argument too is defense-in-depth so a
        // caller that skipped canonicalEmail still matches.
        Users.selectAll()
            .where { (Users.email eq canonicalEmail(email)) and Users.active() }
            .toList()
            .singleOrNull()
            ?.let { it[Users.id].value to records.materialize(it) }
    }

    // The SSO identity (V29): the persistence boundary is UserRecords; the routes (auth/sso, users/SsoIdentity) come later.
    suspend fun findSsoUser(issuer: String, subject: String, email: String): Pair<UInt, User>? =
        records.findSsoUser(issuer, subject, email)
    suspend fun readSsoUser(userId: UInt, credentialRevision: Long, issuer: String): User? =
        records.readSsoUser(userId, credentialRevision, issuer)
    suspend fun ssoIdentity(id: UInt): SsoIdentityStanding? = records.ssoIdentity(id)
    suspend fun assignSsoIdentity(id: UInt, issuer: String, subject: String): SsoAssignment =
        records.assignSsoIdentity(id, issuer, subject)
    suspend fun clearSsoIdentity(id: UInt): Boolean = records.clearSsoIdentity(id)
    suspend fun removeSsoIdentity(id: UInt): SsoIdentity? = records.removeSsoIdentity(id)
    suspend fun ssoHolder(issuer: String, subject: String): UInt? = records.ssoHolder(issuer, subject)

    /**
     * Whether an ACTIVE account holds [email]: ONE fixed-shape statement (`SELECT id ... LIMIT 1`, the same predicate as
     * [findWithIdByEmail]), whatever the answer. `/login` runs it before its lock check only to choose how the audit line names the
     * identity, so the 429 refusals cost the same for a known and an unknown address.
     */
    suspend fun accountExists(email: String): Boolean = suspendTransaction(database) {
        Users.select(Users.id)
            .where { (Users.email eq canonicalEmail(email)) and Users.active() }
            .limit(1)
            .toList()
            .isNotEmpty()
    }

    // The plaintext rules (min length, bcrypt byte ceiling) are route-side by necessity:
    // only the bcrypt hash ever reaches the service.
    suspend fun updatePassword(id: UInt, passwordHash: String): Int = suspendTransaction(database) {
        updatePasswordInTransaction(id, passwordHash, expectedRevision = null)
    }

    /**
     * Set the per-user language (V1). Returns 1, or 0 when the id is unknown or
     * soft-deleted (the route 404s). Idempotent.
     */
    suspend fun setLanguage(id: UInt, language: String): Int = suspendTransaction(database) {
        validateLanguage(language) // re-checked service-side so direct callers stay guarded
        Users.update({ (Users.id eq id) and Users.active() }) {
            it[Users.language] = language
        }
    }

    suspend fun list(filter: UserListFilter, paging: PageRequest): UserListResult =
        suspendTransaction(database) {
            val predicate: Op<Boolean> = buildPredicate(filter) and Users.active()
            val total = Users.selectAll().where { predicate }.count()
            val rows = Users.selectAll()
                .where { predicate }
                .applyPaging(paging, SORTABLE_COLUMNS)
                .toList()
            // One batch query for the page's disabled sets — not a per-row lookup.
            val featuresByUser = records.disabledFeaturesByUserIds(rows.map { it[Users.id].value })
            val items = rows.map { row ->
                val id = row[Users.id].value
                records.materialize(row, featuresByUser[id].orEmpty().toSet()).toResponse(id)
            }
            UserListResult(items = items, total = total)
        }

    /**
     * The user-picker lookup for any signed-in user: ACTIVE users only, projected to `{id, name, email}`. [q] (the route requires
     * it, 2 to 100 characters) matches name OR email, case- and accent-insensitively, on ONE predicate for the count and the
     * rows. Unlike [list] it carries no role, feature or language filter, and nothing but the three fields leaves the service.
     */
    suspend fun directory(q: String, paging: PageRequest): UserDirectoryResult =
        suspendTransaction(database) {
            val match = Users.name.containsNormalized(q) or Users.email.containsNormalized(q)
            val predicate: Op<Boolean> = match and Users.active()
            val total = Users.selectAll().where { predicate }.count()
            val rows = Users.select(Users.id, Users.name, Users.email)
                .where { predicate }
                .applyPaging(paging, DIRECTORY_COLUMNS)
                .toList()
            val items = rows.map { UserDirectoryEntry(it[Users.id].value, it[Users.name], it[Users.email]) }
            UserDirectoryResult(items = items, total = total)
        }

    /**
     * Wholesale-replace the user's disabled-feature set (V5). Returns 1, or 0 when the id is
     * unknown or soft-deleted (the route 404s). Idempotent — a same-set re-PUT is a no-op
     * replace, not a transition. The row is locked `FOR NO KEY UPDATE` first, so enabling MFA on an account with an Okta identity
     * bumps its credential revision (ending its sessions and pending SSO handoffs) against the same state an assignment judged.
     * Kept for tests and callers that need no previous value: it delegates to [replaceDisabledFeatures], which the route that audits
     * the change calls (there is no production caller of this one).
     */
    suspend fun setDisabledFeatures(id: UInt, features: Set<Feature>): Int =
        if (replaceDisabledFeatures(id, features) == null) 0 else 1

    /**
     * [setDisabledFeatures] returning the set it REPLACED (read under the row lock), or null for an unknown or soft-deleted id. The
     * audit of a feature change is judged against this, never against a read taken in another transaction: a concurrent write between
     * that read and this lock would otherwise leave a real change unaudited.
     */
    suspend fun replaceDisabledFeatures(id: UInt, features: Set<Feature>): Set<Feature>? = suspendTransaction(database) {
        val account = Users.select(Users.id, Users.ssoIssuer)
            .where { (Users.id eq id) and Users.active() }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate).toList().singleOrNull()
            ?: return@suspendTransaction null
        val previous = records.featuresOf(id)
        if (previous == features) return@suspendTransaction previous
        UserDisabledFeatures.deleteWhere { UserDisabledFeatures.userId eq id }
        features.forEach { f ->
            UserDisabledFeatures.insert {
                it[userId] = id
                it[feature] = f.name
            }
        }
        if (Feature.MFA in previous && Feature.MFA !in features && account[Users.ssoIssuer] != null) {
            Users.update({ Users.id eq id }) { it[credentialRevision] = credentialRevision + 1 }
        }
        previous
    }

    /** Outcome of a last-admin-guarded mutation (see [updateGuarded]/[deleteGuarded]). */
    enum class GuardedMutation { DONE, NOT_FOUND, LAST_ADMIN }

    /**
     * [updateGuardedWithPrevious]'s result: the outcome and, only for [GuardedMutation.DONE], the role and the (name, canonical email)
     * the row held under the lock.
     */
    data class GuardedUpdate(val outcome: GuardedMutation, val previousRole: UserRole? = null, val previous: Pair<String, String>? = null)

    /**
     * Updates the identity fields + role inside ONE transaction with the last-admin check —
     * password and passwordChangedAt stay untouched. The check and the mutation share the
     * transaction (admin rows and the target locked by [lockAdminsAndTarget]), so two concurrent demotes
     * cannot both observe "two admins left" and demote both — the read-then-count-then-update
     * split across separate transactions was a TOCTOU. Promoting or re-addressing an account that
     * holds an Okta identity bumps its credential revision (the identity was assigned to a regular
     * account under that email; its sessions and pending handoffs end).
     */
    suspend fun updateGuarded(id: UInt, name: String, email: String, role: UserRole): GuardedMutation =
        updateGuardedWithPrevious(id, name, email, role).outcome

    /**
     * [updateGuarded] also returning the role, name and email the row held under the lock. The audit of a role, name or email change
     * is judged against these, never against a read taken in another transaction: a concurrent write between that read and this lock
     * would otherwise leave a real change unaudited (or audit a wrong "from").
     */
    suspend fun updateGuardedWithPrevious(id: UInt, name: String, email: String, role: UserRole): GuardedUpdate =
        suspendTransaction(database) {
            validateNameAndEmail(name, email) // re-checked service-side so direct callers stay guarded
            // The active admins AND the target are locked by ONE statement, so every lock comes in ascending id order. That keeps
            // the last-admin invariant and serializes an identity assignment with a promotion or an email change, without a
            // lock cycle even when the target is a just-promoted low id ("Row locks vs. FK locks", persistence.md).
            val (adminCount, row) = lockAdminsAndTarget(id)
            row ?: return@suspendTransaction GuardedUpdate(GuardedMutation.NOT_FOUND)
            val existingRole = UserRole.valueOf(row[Users.role])
            if (existingRole == UserRole.ADMIN && role != UserRole.ADMIN && adminCount <= 1) {
                return@suspendTransaction GuardedUpdate(GuardedMutation.LAST_ADMIN)
            }
            val canonical = canonicalEmail(email)
            val previousIdentity = row[Users.name] to row[Users.email]
            val endSessions = row[Users.ssoIssuer] != null && (row[Users.email] != canonical || existingRole != role)
            val rows = Users.update({ (Users.id eq id) and Users.active() }) {
                it[Users.name] = name
                // Canonical identity, folded here too (defense-in-depth like findWithIdByEmail).
                it[Users.email] = canonical
                it[Users.role] = role.name
                if (endSessions) it[credentialRevision] = credentialRevision + 1
            }
            if (rows == 0) GuardedUpdate(GuardedMutation.NOT_FOUND) else GuardedUpdate(GuardedMutation.DONE, existingRole, previousIdentity)
        }

    /**
     * Soft delete with the last-admin check in the SAME transaction (see [updateGuarded]):
     * blocks login, refresh rejects `user_gone`, the V1 partial index frees the email and the V29 one frees the Okta identity.
     */
    suspend fun deleteGuarded(id: UInt): GuardedMutation = suspendTransaction(database) {
        val (adminCount, row) = lockAdminsAndTarget(id) // the one statement of [updateGuarded]
        row ?: return@suspendTransaction GuardedMutation.NOT_FOUND
        if (UserRole.valueOf(row[Users.role]) == UserRole.ADMIN && adminCount <= 1) {
            return@suspendTransaction GuardedMutation.LAST_ADMIN
        }
        val rows = Users.update({ (Users.id eq id) and Users.active() }) {
            it[markedAsDeleted] = true
        }
        if (rows == 0) GuardedMutation.NOT_FOUND else GuardedMutation.DONE
    }

    /** Backs the routes' fast-path 409 pre-checks (the ordering gate; correctness lives in
     *  the guarded mutations above). */
    suspend fun countActiveAdmins(): Long = suspendTransaction(database) {
        Users.selectAll().where { (Users.role eq UserRole.ADMIN.name) and Users.active() }.count()
    }

    // ONE statement locks every active admin AND the target (`ORDER BY id`, `FOR NO KEY UPDATE`), so the locks are taken in
    // ascending id order whoever the target is: two separate statements (admins, then the target) would let transactions lock a
    // just-promoted low id in different positions and close a cycle. The second transaction blocks on the first's locks and
    // re-evaluates the predicate after its commit, so a demoted/deleted row no longer counts (a row promoted meanwhile is missed:
    // an undercount, at worst a false LAST_ADMIN 409, never a lost admin). NOT plain FOR UPDATE: `users`
    // rows are FK-referenced by ADR writes (participants, events, authors), whose FOR KEY SHARE locks would otherwise stall
    // every user edit and could close a lock cycle; no key changes here. Admins are few — counting in memory is fine.
    // Returns the number of active admins (the target included when it is one) and the target's row, null when it is not active.
    private suspend fun lockAdminsAndTarget(id: UInt): Pair<Int, ResultRow?> {
        val rows = Users.selectAll()
            .where { ((Users.role eq UserRole.ADMIN.name) or (Users.id eq id)) and Users.active() }
            .orderBy(Users.id to SortOrder.ASC)
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate)
            .toList()
        return rows.count { it[Users.role] == UserRole.ADMIN.name } to rows.firstOrNull { it[Users.id].value == id }
    }

    private fun buildPredicate(filter: UserListFilter): Op<Boolean> {
        var op: Op<Boolean> = Op.TRUE
        filter.name?.takeIf { it.isNotBlank() }?.let { op = op and (Users.name.containsNormalized(it)) }
        filter.email?.takeIf { it.isNotBlank() }?.let { op = op and (Users.email.containsNormalized(it)) }
        filter.role?.let { op = op and (Users.role eq it.name) }
        filter.feature?.let { f ->
            // The route guarantees featureEnabled is non-null whenever feature is set.
            val disabled = UserDisabledFeatures
                .select(UserDisabledFeatures.userId)
                .where { UserDisabledFeatures.feature eq f.name }
            op = op and if (filter.featureEnabled == false) {
                Users.id inSubQuery disabled
            } else {
                Users.id notInSubQuery disabled
            }
        }
        return op
    }

    /** Bootstrap: rotate a user's password only while they still carry [expectedHash]. */
    suspend fun rotatePasswordIfHashMatches(email: String, expectedHash: String, newHash: String): Int =
        suspendTransaction(database) {
            Users.update({ (Users.email eq email) and (Users.passwordHash eq expectedHash) and Users.active() }) {
                it[passwordHash] = newHash
                it[passwordChangedAt] = nowMillis()
                it[credentialRevision] = Users.credentialRevision + 1
            }
        }

    /** Bootstrap: how many active accounts still carry [hash] (the well-known seed password). */
    suspend fun countActiveWithPasswordHash(hash: String): Long = suspendTransaction(database) {
        Users.selectAll().where { (Users.passwordHash eq hash) and Users.active() }.count()
    }
}

/**
 * The ONE password write for the admin PUT and the reset confirmation (both land here; the only other writer is the
 * boot-time seed rotation, [UserService.rotatePasswordIfHashMatches], conditional on the old hash); the caller owns the
 * transaction, so a reset grant's consumption and the credential change commit together. A non-null
 * [expectedRevision] makes the write conditional on the account's credential generation. The revision
 * increment shares the hash update, so no token can observe a new password with the old credential
 * generation (or vice versa).
 */
internal suspend fun updatePasswordInTransaction(
    id: UInt,
    passwordHash: String,
    expectedRevision: Long?,
    changedAt: Long = nowMillis(),
): Int = with(UserService.Users) {
    update({
        (UserService.Users.id eq id) and active() and
            (expectedRevision?.let { credentialRevision eq it } ?: Op.TRUE)
    }) {
        it[UserService.Users.passwordHash] = passwordHash
        it[passwordChangedAt] = changedAt
        it[credentialRevision] = credentialRevision + 1
    }
}
