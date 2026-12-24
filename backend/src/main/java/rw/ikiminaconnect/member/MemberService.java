package rw.ikiminaconnect.member;

import java.math.BigDecimal;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.ikiminaconnect.audit.AuditService;
import rw.ikiminaconnect.auth.InviteService;
import rw.ikiminaconnect.common.BadRequestException;
import rw.ikiminaconnect.common.ConflictException;
import rw.ikiminaconnect.common.NotFoundException;
import rw.ikiminaconnect.organization.Organization;
import rw.ikiminaconnect.organization.OrganizationRepository;
import rw.ikiminaconnect.savings.SavingsService;
import rw.ikiminaconnect.savings.ShareHolding;
import rw.ikiminaconnect.savings.ShareHoldingRepository;

@Service
public class MemberService {

    private final MemberRepository memberRepository;
    private final OrganizationRepository organizationRepository;
    private final ShareHoldingRepository shareHoldingRepository;
    private final SavingsService savingsService;
    private final InviteService inviteService;
    private final AuditService auditService;

    public MemberService(
            MemberRepository memberRepository,
            OrganizationRepository organizationRepository,
            ShareHoldingRepository shareHoldingRepository,
            SavingsService savingsService,
            InviteService inviteService,
            AuditService auditService) {
        this.memberRepository = memberRepository;
        this.organizationRepository = organizationRepository;
        this.shareHoldingRepository = shareHoldingRepository;
        this.savingsService = savingsService;
        this.inviteService = inviteService;
        this.auditService = auditService;
    }

    @Transactional(readOnly = true)
    public Page<MemberSummary> list(UUID organizationId, String search, Pageable pageable) {
        Page<AppUser> page = (search == null || search.isBlank())
                ? memberRepository.findAllByOrganizationId(organizationId, pageable)
                : memberRepository.findAllByOrganizationIdAndFullNameContainingIgnoreCase(
                        organizationId, search, pageable);
        return page.map(this::toSummary);
    }

    @Transactional(readOnly = true)
    public List<GuarantorCandidateDto> guarantorCandidates(UUID organizationId, UUID excludeMemberId) {
        return memberRepository
                .findAllByOrganizationIdAndIdNotAndStatus(organizationId, excludeMemberId, MemberStatus.active)
                .stream()
                .map(GuarantorCandidateDto::from)
                .toList();
    }

    @Transactional(readOnly = true)
    public MemberDetail get(UUID organizationId, UUID memberId) {
        AppUser user = memberRepository.findByIdAndOrganizationId(memberId, organizationId)
                .orElseThrow(() -> new NotFoundException("Member not found."));
        return toDetail(user);
    }

    @Transactional
    public CreateMemberResponse create(
            UUID organizationId, CreateMemberRequest request, UUID actorId, String actorName) {
        if (memberRepository.existsByNationalId(request.nationalId())) {
            throw new ConflictException("A user with this national ID already exists on the platform.");
        }
        if (memberRepository.existsByEmail(request.email())) {
            throw new ConflictException("Another account already uses this email address.");
        }
        if (memberRepository.existsByOrganizationIdAndEmployeeId(organizationId, request.employeeId())) {
            throw new ConflictException("A member with this employee ID already exists in this organization.");
        }

        Organization organization = organizationRepository.findById(organizationId)
                .orElseThrow(() -> new NotFoundException("Organization not found."));

        // No password yet: the member chooses one through their invite link
        // (gap-closure phase 9), so nobody — not even this admin — can sign
        // in as them before they do.
        AppUser member = new AppUser(
                organization,
                request.nationalId(),
                request.employeeId(),
                request.fullName(),
                request.email(),
                request.phone(),
                request.department(),
                request.position(),
                null,
                request.monthlySalaryRwf() == null ? BigDecimal.ZERO : request.monthlySalaryRwf());
        member.addRole(Role.MEMBER, false);
        // Staff-added, not self-registered — the adding admin already vouches
        // for this person's identity, so there's no email-ownership gap to
        // close here (unlike POST /auth/register). See EmailVerificationFilter.
        member.verifyEmail();
        // Otherwise stuck at the entity's default (pending) forever — nothing
        // else in the system ever moves a member out of it. The self-
        // registering admin created by AuthService.register() already does
        // this; staff-added members need the same real, meaningful status.
        member.activate();
        member = memberRepository.save(member);

        shareHoldingRepository.save(new ShareHolding(member.getId(), organizationId));

        auditService.record(organizationId, actorId, actorName, "Added member", member.getFullName());

        InviteService.InviteResult invite = inviteService.issue(member, organization.getName());
        return new CreateMemberResponse(toSummary(member), invite.inviteLink(), invite.emailSent());
    }

    /** Issues a fresh invite link (retiring older ones) for a member who hasn't accepted yet. */
    @Transactional
    public InviteResponse resendInvite(UUID organizationId, UUID memberId, UUID actorId, String actorName) {
        AppUser member = memberRepository.findByIdAndOrganizationId(memberId, organizationId)
                .orElseThrow(() -> new NotFoundException("Member not found."));
        if (!member.isInvitePending()) {
            throw new ConflictException(member.getFullName() + " has already accepted their invitation.");
        }
        InviteService.InviteResult invite = inviteService.issue(member, member.getOrganization().getName());
        auditService.record(organizationId, actorId, actorName, "Resent member invitation", member.getFullName());
        return new InviteResponse(invite.inviteLink(), invite.emailSent());
    }

    @Transactional
    public MemberDetail updateRoles(
            UUID organizationId, UUID memberId, UpdateRolesRequest request, UUID actorId, String actorName) {
        AppUser member = memberRepository.findByIdAndOrganizationId(memberId, organizationId)
                .orElseThrow(() -> new NotFoundException("Member not found."));
        // An admin removing their own ORG_ADMIN role would lock themselves
        // out of administration; with no other admin nobody could undo it.
        if (member.getId().equals(actorId) && !request.roles().contains(Role.ORG_ADMIN)) {
            throw new ConflictException("You can't remove your own Organization Admin role. "
                    + "Ask another administrator to do it.");
        }
        // Every member always keeps the base MEMBER role, matching
        // org-admin/Users.tsx's own client-side guarantee of the same thing.
        var roles = new LinkedHashSet<>(request.roles());
        roles.add(Role.MEMBER);
        member.replaceRoles(roles);
        auditService.record(organizationId, actorId, actorName, "Updated member roles", member.getFullName());
        return toDetail(member);
    }

    @Transactional
    public MemberDetail updateStatus(
            UUID organizationId, UUID memberId, UpdateStatusRequest request, UUID actorId, String actorName) {
        if (request.status() != MemberStatus.active && request.status() != MemberStatus.suspended) {
            throw new BadRequestException("Status must be 'active' or 'suspended'.");
        }
        AppUser member = memberRepository.findByIdAndOrganizationId(memberId, organizationId)
                .orElseThrow(() -> new NotFoundException("Member not found."));
        // Suspending yourself logs you out with no way back in; if you are the
        // only administrator, nobody could reactivate you.
        if (member.getId().equals(actorId) && request.status() == MemberStatus.suspended) {
            throw new ConflictException("You can't suspend your own account.");
        }
        boolean validTransition = (request.status() == MemberStatus.active && member.getStatus() == MemberStatus.suspended)
                || (request.status() == MemberStatus.suspended && member.getStatus() == MemberStatus.active);
        if (!validTransition) {
            throw new ConflictException(
                    "Cannot change status from " + member.getStatus() + " to " + request.status() + ".");
        }
        if (request.status() == MemberStatus.active) {
            member.activate();
        } else {
            member.suspend();
        }
        auditService.record(organizationId, actorId, actorName, "Set member status to " + request.status(), member.getFullName());
        return toDetail(member);
    }

    /**
     * ORG_ADMIN only (enforced by MemberController). Enforces at most one
     * chair per organization by demoting whoever currently holds it — see
     * docs/DECISIONS.md for why a single chair is assumed, matching the
     * business rule's "the Committee Chair" (singular) framing.
     */
    @Transactional
    public MemberDetail setCommitteeChair(
            UUID organizationId, UUID memberId, SetCommitteeChairRequest request, UUID actorId, String actorName) {
        AppUser member = memberRepository.findByIdAndOrganizationId(memberId, organizationId)
                .orElseThrow(() -> new NotFoundException("Member not found."));
        boolean chair = request.chair();

        if (chair) {
            if (!member.hasRole(Role.LOAN_COMMITTEE)) {
                throw new ConflictException(
                        "Only a member holding the Loan Committee role can be made chair. Assign that role first.");
            }
            if (member.isCommitteeChair()) {
                throw new ConflictException(member.getFullName() + " is already the Loan Committee Chair.");
            }
            memberRepository.findCommitteeChairByOrganizationId(organizationId)
                    .ifPresent(existingChair -> {
                        existingChair.setCommitteeChair(false);
                        auditService.record(organizationId, actorId, actorName,
                                "Removed Loan Committee Chair (replaced by " + member.getFullName() + ")",
                                existingChair.getFullName());
                    });
        } else if (!member.isCommitteeChair()) {
            throw new ConflictException(member.getFullName() + " is not currently the Loan Committee Chair.");
        }

        member.setCommitteeChair(chair);
        auditService.record(organizationId, actorId, actorName,
                chair ? "Assigned Loan Committee Chair" : "Removed Loan Committee Chair", member.getFullName());
        return toDetail(member);
    }

    private MemberSummary toSummary(AppUser user) {
        BigDecimal balance = savingsService.currentBalance(user.getOrganizationId(), user.getId());
        List<String> roles = user.getRoles().stream().map(r -> r.getRole().toValue()).toList();
        return new MemberSummary(
                user.getId(), user.getNationalId(), user.getEmployeeId(), user.getFullName(),
                user.getDepartment(), user.getPosition(), user.getStatus().name(),
                user.getDateJoined(), balance, roles, user.getMonthlySalaryRwf(), user.isCommitteeChair(),
                user.isInvitePending());
    }

    private MemberDetail toDetail(AppUser user) {
        BigDecimal balance = savingsService.currentBalance(user.getOrganizationId(), user.getId());
        int totalShares = shareHoldingRepository
                .findByMemberIdAndOrganizationId(user.getId(), user.getOrganizationId())
                .map(ShareHolding::getTotalShares)
                .orElse(0);
        List<String> roles = user.getRoles().stream().map(r -> r.getRole().toValue()).toList();

        return new MemberDetail(
                user.getId(), user.getOrganizationId(), user.getNationalId(), user.getEmployeeId(),
                user.getFullName(), user.getEmail(), user.getPhone(), user.getDepartment(), user.getPosition(),
                user.getStatus().name(), user.getDateJoined(), user.getMonthlySalaryRwf(), roles,
                user.isCommitteeChair(), balance, totalShares);
    }
}
