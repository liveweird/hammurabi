package ch.nokillswit.users

import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.db.active
import ch.nokillswit.infra.validation.canonicalEmail
import ch.nokillswit.plugins.isUniqueViolation
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.r2dbc.*
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

/**
 * Materializes user records and owns the persistence boundary for their optional SSO identity (V29): one `(issuer, subject)` pair
 * per ACTIVE account, assigned by an ADMIN (Adder's, minus its live-channel call). Every write that decides on the identity locks the
 * target row `FOR NO KEY UPDATE` ("Row locks vs. FK locks", `persistence.md`) and bumps `credential_revision`, which ends every
 * session and pending handoff of that account.
 */
internal class UserRecords(private val database: R2dbcDatabase) {
    suspend fun materialize(row: ResultRow): User = materialize(row, featuresOf(row[UserService.Users.id].value))

    fun materialize(row: ResultRow, disabledFeatures: Set<Feature>): User = User(
        name = row[UserService.Users.name],
        email = row[UserService.Users.email],
        passwordHash = row[UserService.Users.passwordHash],
        role = UserRole.valueOf(row[UserService.Users.role]),
        disabledFeatures = disabledFeatures,
        passwordChangedAt = row[UserService.Users.passwordChangedAt],
        credentialRevision = row[UserService.Users.credentialRevision],
        language = row[UserService.Users.language],
    )

    suspend fun disabledFeaturesByUserIds(ids: List<UInt>): Map<UInt, List<Feature>> =
        if (ids.isEmpty()) emptyMap()
        else UserService.UserDisabledFeatures.selectAll()
            .where { UserService.UserDisabledFeatures.userId inList ids }
            .toList()
            .groupBy(
                { it[UserService.UserDisabledFeatures.userId].value },
                { Feature.valueOf(it[UserService.UserDisabledFeatures.feature]) },
            )

    /**
     * The callback's lookup: the active account holding this identity, its verified email and its eligibility. The row lock only
     * makes the read wait behind an in-flight writer of the account (an assignment, a promotion, an email or MFA change); it holds
     * nothing past this transaction, so the sign-in that follows is judged again by [readSsoUser]'s revision check.
     */
    suspend fun findSsoUser(issuer: String, subject: String, email: String): Pair<UInt, User>? = suspendTransaction(database) {
        val row = UserService.Users.selectAll().where {
            (UserService.Users.ssoIssuer eq issuer) and
                (UserService.Users.ssoSubject eq subject) and UserService.Users.active()
        }.forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate).toList().singleOrNull() ?: return@suspendTransaction null
        val id = row[UserService.Users.id].value
        val user = materialize(row)
        (id to user).takeIf { user.email == canonicalEmail(email) && user.ssoEligible }
    }

    /**
     * The handoff exchange's read: an old handoff cannot cross any identity, role, email, MFA or password revision, because the
     * revision it carries must still equal the stored one, and the identity must still be held under the CONFIGURED [issuer] (as
     * [findSsoUser] matched it: a stored identity of another provider address is never a sign-in). The row lock only waits behind
     * an in-flight writer of the account.
     */
    suspend fun readSsoUser(userId: UInt, credentialRevision: Long, issuer: String): User? = suspendTransaction(database) {
        val row = UserService.Users.selectAll().where {
            (UserService.Users.id eq userId) and
                (UserService.Users.credentialRevision eq credentialRevision) and UserService.Users.active()
        }.forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate).toList().singleOrNull() ?: return@suspendTransaction null
        materialize(row).takeIf { it.ssoEligible && row[UserService.Users.ssoIssuer] == issuer }
    }

    /**
     * The id of the ACTIVE account holding this identity, whatever its role, email or MFA: for the AUDIT line of a refused sign-in
     * (which account the refusal concerned). Never an answer to a caller.
     */
    suspend fun ssoHolder(issuer: String, subject: String): UInt? = suspendTransaction(database) {
        UserService.Users.select(UserService.Users.id).where {
            (UserService.Users.ssoIssuer eq issuer) and (UserService.Users.ssoSubject eq subject) and UserService.Users.active()
        }.limit(1).toList().singleOrNull()?.get(UserService.Users.id)?.value
    }

    suspend fun ssoIdentity(id: UInt): SsoIdentityStanding? = suspendTransaction(database) {
        UserService.Users.selectAll()
            .where { (UserService.Users.id eq id) and UserService.Users.active() }
            .toList().singleOrNull()?.let { row ->
                val issuer = row[UserService.Users.ssoIssuer]
                val subject = row[UserService.Users.ssoSubject]
                val identity = if (issuer == null || subject == null) null else SsoIdentity(issuer, subject)
                SsoIdentityStanding(identity, materialize(row).ssoIneligibility)
            }
    }

    suspend fun assignSsoIdentity(id: UInt, issuer: String, subject: String): SsoAssignment {
        require(issuer.isNotEmpty() && issuer.length <= MAX_SSO_ISSUER_LENGTH)
        validateSsoSubject(subject)
        return catchingFailures({
            suspendTransaction(database) {
                val row = UserService.Users.selectAll()
                    .where { (UserService.Users.id eq id) and UserService.Users.active() }
                    .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate).toList().singleOrNull()
                    ?: return@suspendTransaction SsoAssignment.NOT_FOUND
                if (!materialize(row).ssoEligible) return@suspendTransaction SsoAssignment.INELIGIBLE
                if (row[UserService.Users.ssoIssuer] == issuer && row[UserService.Users.ssoSubject] == subject) {
                    return@suspendTransaction SsoAssignment.UNCHANGED
                }
                // Active holders only: the partial index (V29) frees the identity of a soft-deleted account.
                val occupied = UserService.Users.select(UserService.Users.id).where {
                    (UserService.Users.ssoIssuer eq issuer) and (UserService.Users.ssoSubject eq subject) and
                        UserService.Users.active()
                }.limit(1).toList().isNotEmpty()
                if (occupied) return@suspendTransaction SsoAssignment.IDENTITY_CONFLICT
                UserService.Users.update({ UserService.Users.id eq id }) {
                    it[ssoIssuer] = issuer
                    it[ssoSubject] = subject
                    it[credentialRevision] = credentialRevision + 1
                }
                SsoAssignment.ASSIGNED
            }
        }) { failure ->
            // Two concurrent assignments of one identity: the loser meets the partial unique index.
            if (failure.isUniqueViolation()) SsoAssignment.IDENTITY_CONFLICT else throw failure
        }
    }

    /** Returns true only for the transaction that removes an active user's assignment. */
    suspend fun clearSsoIdentity(id: UInt): Boolean = removeSsoIdentity(id) != null

    /** The identity this transaction removed (for the audit line), or null when the account has none (or is not active). */
    suspend fun removeSsoIdentity(id: UInt): SsoIdentity? = suspendTransaction(database) {
        val row = UserService.Users.select(UserService.Users.ssoIssuer, UserService.Users.ssoSubject)
            .where { (UserService.Users.id eq id) and UserService.Users.active() }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate).toList().singleOrNull() ?: return@suspendTransaction null
        val issuer = row[UserService.Users.ssoIssuer]
        val subject = row[UserService.Users.ssoSubject]
        if (issuer == null || subject == null) return@suspendTransaction null
        UserService.Users.update({ UserService.Users.id eq id }) {
            it[ssoIssuer] = null
            it[ssoSubject] = null
            it[credentialRevision] = credentialRevision + 1
        }
        SsoIdentity(issuer, subject)
    }

    suspend fun featuresOf(id: UInt): Set<Feature> = UserService.UserDisabledFeatures.selectAll()
        .where { UserService.UserDisabledFeatures.userId eq id }
        .map { Feature.valueOf(it[UserService.UserDisabledFeatures.feature]) }
        .toList().toSet()

    /**
     * The ONE eligibility rule: only a regular account with email MFA off (`Feature.MFA` disabled) may use SSO; the password is the
     * break-glass of the rest. Sign-in matching, assignment and the panel's reasons all read it, so they cannot drift.
     */
    private val User.ssoIneligibility: Set<SsoInactiveReason>
        get() = buildSet {
            if (role != UserRole.USER) add(SsoInactiveReason.ADMIN)
            if (Feature.MFA !in disabledFeatures) add(SsoInactiveReason.EMAIL_MFA)
        }

    private val User.ssoEligible: Boolean
        get() = ssoIneligibility.isEmpty()
}
