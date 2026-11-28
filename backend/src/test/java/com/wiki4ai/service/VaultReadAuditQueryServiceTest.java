package com.wiki4ai.service;

import com.wiki4ai.dto.VaultReadAuditDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.VaultReadAudit;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.VaultReadAuditRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Unit tests for {@link VaultReadAuditQueryService} (WIKI4AI-148).
 *
 * <p>No database and no Spring context: the rules under test are pure service rules —
 * the ADMIN gate refusing before the repository is ever asked, the tri-state
 * {@code granted} text filter, the closed {@code operation} vocabulary, the page-size
 * clamping of the comments read, and the DTO carrying metadata only. The real filter
 * SQL against a real database, and the real credential shapes (human JWT, {@code w4a_}
 * with a vault grant, unbound {@code admin}-scope token), are proven in
 * {@code VaultReadAuditAdminAccessIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("VaultReadAuditQueryService (WIKI4AI-148)")
class VaultReadAuditQueryServiceTest {

    private static final String CALLER = "v148_service_caller";

    @Mock
    private VaultReadAuditRepository repository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private EffectiveAdmin effectiveAdmin;

    @InjectMocks
    private VaultReadAuditQueryService service;

    private User adminUser() {
        User user = new User();
        user.setUsername(CALLER);
        user.setRole(Role.ADMIN);
        return user;
    }

    private void givenAdminGate() {
        given(userRepository.findByUsername(CALLER)).willReturn(Optional.of(adminUser()));
        given(effectiveAdmin.mayActAsAdmin(any())).willReturn(true);
    }

    // ── the gate ───────────────────────────────────────────────────────────────

    @Test
    @DisplayName("a caller the ADMIN rule refuses never reaches the repository")
    void refusedCallerNeverReachesRepository() {
        User plain = new User();
        plain.setUsername(CALLER);
        plain.setRole(Role.USER);
        given(userRepository.findByUsername(CALLER)).willReturn(Optional.of(plain));
        given(effectiveAdmin.mayActAsAdmin(plain)).willReturn(false);

        assertThatThrownBy(() -> service.list(null, null, null, null, 0, 50, CALLER))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("vault read audit")
                // The message must teach the trap's lesson, not just deny:
                .hasMessageContaining("vault:read");

        verify(repository, never()).searchPage(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("an unknown username is refused too — no user, no ADMIN, no read")
    void unknownUserIsRefused() {
        given(userRepository.findByUsername(CALLER)).willReturn(Optional.empty());
        given(effectiveAdmin.mayActAsAdmin(null)).willReturn(false);

        assertThatThrownBy(() -> service.list(null, null, null, null, 0, 50, CALLER))
                .isInstanceOf(AccessDeniedException.class);
    }

    // ── filters: tri-state granted text, closed operation vocabulary ──────────

    @Test
    @DisplayName("granted accepts only 'true'/'false' text (case-insensitive); anything else is a loud 400")
    void grantedFilterIsTriStateText() {
        givenAdminGate();
        given(repository.searchPage(any(), any(), any(), any(), any()))
                .willReturn(new PageImpl<>(List.of()));

        service.list(null, null, "TRUE", null, 0, 50, CALLER);
        ArgumentCaptor<Boolean> captor = ArgumentCaptor.forClass(Boolean.class);
        verify(repository).searchPage(eq(null), eq(null), captor.capture(), eq(null), any());
        assertThat(captor.getValue()).isTrue();

        service.list(null, null, "false", null, 0, 50, CALLER);
        verify(repository).searchPage(eq(null), eq(null), eq(Boolean.FALSE), eq(null), any());

        // blank means no filter, not a filter on the empty string
        service.list(null, null, "  ", null, 0, 50, CALLER);
        verify(repository).searchPage(eq(null), eq(null), eq(null), eq(null), any());

        assertThatThrownBy(() -> service.list(null, null, "maybe", null, 0, 50, CALLER))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("granted");
    }

    @Test
    @DisplayName("operation is the closed V50 vocabulary, case-insensitive; outside it is a 400 naming the four")
    void operationFilterIsClosedVocabulary() {
        givenAdminGate();
        given(repository.searchPage(any(), any(), any(), any(), any()))
                .willReturn(new PageImpl<>(List.of()));

        service.list(null, null, null, "Detail", 0, 50, CALLER);
        verify(repository).searchPage(eq(null), eq(null), eq(null), eq("detail"), any());

        assertThatThrownBy(() -> service.list(null, null, null, "bogus", 0, 50, CALLER))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("detail")
                .hasMessageContaining("list")
                .hasMessageContaining("search")
                .hasMessageContaining("export");
    }

    @Test
    @DisplayName("actorId and entryId pass through untouched — the two forensic questions")
    void idFiltersPassThrough() {
        givenAdminGate();
        given(repository.searchPage(any(), any(), any(), any(), any()))
                .willReturn(new PageImpl<>(List.of()));

        service.list(7L, 4711L, null, null, 0, 50, CALLER);
        verify(repository).searchPage(eq(7L), eq(4711L), eq(null), eq(null), any());
    }

    // ── paging: the comments-read clamping ────────────────────────────────────

    @Test
    @DisplayName("page is floored at 0 and size clamped to 1..100 — no unbounded forensic dump")
    void pagingIsClamped() {
        givenAdminGate();
        given(repository.searchPage(any(), any(), any(), any(), any()))
                .willReturn(new PageImpl<>(List.of()));

        service.list(null, null, null, null, -3, 5000, CALLER);
        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(repository).searchPage(any(), any(), any(), any(), pageable.capture());
        assertThat(pageable.getValue().getPageNumber()).isZero();
        assertThat(pageable.getValue().getPageSize()).isEqualTo(VaultReadAuditQueryService.MAX_PAGE_SIZE);
        // The query carries the ORDER BY; the Pageable must not add a second one.
        assertThat(pageable.getValue().getSort().isUnsorted()).isTrue();

        service.list(null, null, null, null, 0, -4, CALLER);
        verify(repository).searchPage(any(), any(), any(), any(),
                eq(PageRequest.of(0, 1)));
    }

    // ── DTO: metadata only, with the UTC rendering the vault reads use ────────

    @Test
    @DisplayName("the DTO mirrors the row's metadata and renders createdAtUtc; it carries no secret material")
    void dtoCarriesMetadataOnly() {
        givenAdminGate();
        LocalDateTime created = LocalDateTime.of(2026, 1, 10, 12, 0, 0);
        VaultReadAudit row = VaultReadAudit.builder()
                .id(9L)
                .actorId(3L)
                .tokenId(4L)
                .userId(1L)
                .entryId(4711L)
                .operation(VaultReadAudit.OPERATION_SEARCH)
                .granted(false)
                .sensitive(Boolean.TRUE)
                .createdAt(created)
                .build();
        given(repository.searchPage(any(), any(), any(), any(), any()))
                .willReturn(new PageImpl<>(List.of(row)));

        Page<VaultReadAuditDTO> page = service.list(null, null, null, null, 0, 50, CALLER);

        assertThat(page.getContent()).hasSize(1);
        VaultReadAuditDTO dto = page.getContent().get(0);
        assertThat(dto.getId()).isEqualTo(9L);
        assertThat(dto.getActorId()).isEqualTo(3L);
        assertThat(dto.getTokenId()).isEqualTo(4L);
        assertThat(dto.getUserId()).isEqualTo(1L);
        assertThat(dto.getEntryId()).isEqualTo(4711L);
        assertThat(dto.getOperation()).isEqualTo("search");
        assertThat(dto.isGranted()).isFalse();
        assertThat(dto.getSensitive()).isTrue();
        assertThat(dto.getCreatedAt()).isEqualTo(created);
        assertThat(dto.getCreatedAtUtc()).isNotBlank();
    }
}
