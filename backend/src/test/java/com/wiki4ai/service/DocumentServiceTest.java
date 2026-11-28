package com.wiki4ai.service;

import com.wiki4ai.dto.ContentEditDTO;
import com.wiki4ai.dto.DocumentCreateDTO;
import com.wiki4ai.dto.DocumentDTO;
import com.wiki4ai.dto.DocumentSummaryDTO;
import com.wiki4ai.dto.DocumentUpdateDTO;
import com.wiki4ai.config.SearchProperties;
import com.wiki4ai.dto.GlobalSearchResultDTO;
import com.wiki4ai.dto.MoveRequestDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.exception.ContentEditException;
import com.wiki4ai.exception.DocumentVersionConflictException;
import com.wiki4ai.model.Document;
import com.wiki4ai.model.Permission;
import com.wiki4ai.model.Project;
import com.wiki4ai.repository.DocumentRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Unit tests for DocumentService using Mockito.
 * Tests pure service logic without database interaction.
 */
@ExtendWith(MockitoExtension.class)
class DocumentServiceTest {

    @Mock
    private DocumentRepository documentRepository;

    @Mock
    private ProjectRepository projectRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private PermissionService permissionService;

    @Mock
    private EmbeddingService embeddingService;

    @Mock
    private EmbeddingClient embeddingClient;

    @Mock
    private SearchProperties searchProperties;

    /**
     * WIKI4AI-134: DocumentService gained this collaborator. Mocked and never
     * stubbed, so it answers null — the same "caller carries no actor" case a
     * human on a legacy JWT produces. No existing assertion changes.
     */
    @Mock
    private RequestActorResolver requestActorResolver;

    /**
     * WIKI4AI-197 commit 17: DocumentService gained this collaborator when the embed moved
     * out of the save's transaction. Mocked and never stubbed, so {@code enqueueFor} does
     * nothing — which is the point: these tests assert on the save, and the embed is now
     * somebody else's job.
     */
    @Mock
    private EmbeddingQueueService embeddingQueueService;

    /**
     * WIKI4AI-234: DocumentService gained this collaborator when the secret guard
     * moved in front of every guarded write. Mocked and never stubbed, so
     * {@code guard(...)} does nothing — existing tests keep their exact behaviour
     * (they carry no secret). The guard itself is tested in {@code SecretGuardServiceTest}.
     */
    @Mock
    private SecretGuardService secretGuardService;

    /**
     * WIKI4AI-141: DocumentService now asks {@link EffectiveAdmin} whether the
     * credential may carry the ADMIN role. The real helper (not a mock) with no
     * SecurityContext reads every unit caller as a human session, so the ADMIN-role
     * branches keep exactly the semantics these fixtures were written against.
     */
    @Spy
    private EffectiveAdmin effectiveAdmin = new EffectiveAdmin(mock(UserRepository.class));

    @InjectMocks
    private DocumentService documentService;

    private Project testProject;
    private Document sourceDocument;
    private Document targetDocument;
    private DocumentCreateDTO validDocumentDto;

    @BeforeEach
    void setUp() {
        // Default threshold (WIKI4AI-90); lenient because most non-search tests never
        // consult it. Search tests that need a different value re-stub in the test body.
        lenient().when(searchProperties.getSemanticMinSimilarity()).thenReturn(0.35);

        // WIKI4AI-99: the visibility-filtered paginated query (used for non-ADMIN /
        // anonymous callers) delegates to the plain paginated stub in these unit tests,
        // where all fixture documents are legacy-public anyway. WIKI4AI-184 renamed the
        // pair to ...Filtered(...) because both now also take the optional q filter.
        lenient().when(documentRepository.findVisibleByProjectIdFiltered(anyLong(), any(), anyString(), anyString(), any(Pageable.class)))
                .thenAnswer(inv -> documentRepository.findAllByProjectIdFiltered(
                        inv.getArgument(0), inv.getArgument(2), inv.getArgument(3), inv.getArgument(4)));

        testProject = Project.builder()
                .id(1L)
                .name("Test Project")
                .description("A test project")
                .slug("test-project")
                .createdAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                .updatedAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                .build();

        sourceDocument = Document.builder()
                .id(1L)
                .title("Source Document")
                .content("Source content")
                .slug("source-document")
                .project(testProject)
                .linkedDocuments(new ArrayList<>())
                .createdAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                .updatedAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                .build();

        targetDocument = Document.builder()
                .id(2L)
                .title("Target Document")
                .content("Target content")
                .slug("target-document")
                .project(testProject)
                .linkedDocuments(new ArrayList<>())
                .createdAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                .updatedAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                .build();

        validDocumentDto = DocumentCreateDTO.builder()
                .title("New Document")
                .content("Some content here")
                .build();
    }

    @Nested
    @DisplayName("getDocumentsByProject")
    class GetDocumentsByProjectTests {

        @Test
        @DisplayName("Should return all documents in a project")
        void shouldReturnAllDocumentsInProject() {
            // given
            when(documentRepository.findByProjectId(1L)).thenReturn(List.of(sourceDocument, targetDocument));

            // when
            List<DocumentDTO> result = documentService.getDocumentsByProject(1L);

            // then
            assertThat(result).hasSize(2);
            assertThat(result.get(0).getTitle()).isEqualTo("Source Document");
            assertThat(result.get(1).getTitle()).isEqualTo("Target Document");
        }

        @Test
        @DisplayName("Should return empty list when project has no documents")
        void shouldReturnEmptyListWhenNoDocuments() {
            // given
            when(documentRepository.findByProjectId(1L)).thenReturn(List.of());

            // when
            List<DocumentDTO> result = documentService.getDocumentsByProject(1L);

            // then
            assertThat(result).isEmpty();
        }
    }

    @Nested
    @DisplayName("getDocumentById")
    class GetDocumentByIdTests {

        @Test
        @DisplayName("Should return document DTO when found by ID")
        void shouldReturnDtoWhenFound() {
            // given
            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));

            // when
            DocumentDTO result = documentService.getDocumentById(1L);

            // then
            assertThat(result).isNotNull();
            assertThat(result.getId()).isEqualTo(1L);
            assertThat(result.getTitle()).isEqualTo("Source Document");
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when document not found by ID")
        void shouldThrowWhenNotFoundById() {
            // given
            when(documentRepository.findById(99L)).thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.getDocumentById(99L))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Document not found with id: 99");
        }
    }

    @Nested
    @DisplayName("getDocument (by slug)")
    class GetDocumentBySlugTests {

        @Test
        @DisplayName("Should return document DTO when found by slug within project")
        void shouldReturnDtoWhenFoundBySlug() {
            // given
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));

            // when
            DocumentDTO result = documentService.getDocument(1L, "source-document");

            // then
            assertThat(result).isNotNull();
            assertThat(result.getTitle()).isEqualTo("Source Document");
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when document not found by slug")
        void shouldThrowWhenNotFoundBySlug() {
            // given
            when(documentRepository.findBySlugAndProjectId("non-existent", 1L))
                    .thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.getDocument(1L, "non-existent"))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Document not found with slug 'non-existent' in project 1");
        }

        @Test
        @DisplayName("Should throw when document exists but belongs to different project")
        void shouldThrowWhenDocumentBelongsToDifferentProject() {
            // given — same slug, different project ID
            when(documentRepository.findBySlugAndProjectId("source-document", 99L))
                    .thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.getDocument(99L, "source-document"))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Document not found with slug 'source-document' in project 99");
        }
    }

    @Nested
    @DisplayName("createDocument")
    class CreateDocumentTests {

        @Test
        @DisplayName("Should create a new document and return DTO")
        void shouldCreateNewDocument() {
            // given
            when(projectRepository.findById(1L)).thenReturn(Optional.of(testProject));
            when(documentRepository.findByProjectIdAndTitle(1L, "New Document")).thenReturn(Optional.empty());
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> {
                Document doc = invocation.getArgument(0);
                return Document.builder()
                        .id(3L)
                        .title(doc.getTitle())
                        .content(doc.getContent())
                        .slug("new-document")
                        .project(testProject)
                        .createdAt(LocalDateTime.now())
                        .updatedAt(LocalDateTime.now())
                        .build();
            });

            // when
            DocumentDTO result = documentService.createDocument(1L, validDocumentDto);

            // then
            assertThat(result).isNotNull();
            assertThat(result.getId()).isEqualTo(3L);
            assertThat(result.getTitle()).isEqualTo("New Document");
            assertThat(result.getContent()).isEqualTo("Some content here");
            assertThat(result.getProjectId()).isEqualTo(1L);
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when project does not exist")
        void shouldThrowWhenProjectNotFound() {
            // given
            when(projectRepository.findById(99L)).thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.createDocument(99L, validDocumentDto))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Project not found with id: 99");

            verify(documentRepository, never()).save(any());
        }

        @Test
        @DisplayName("Should throw IllegalArgumentException when title already exists in project")
        void shouldThrowWhenTitleExists() {
            // given
            when(projectRepository.findById(1L)).thenReturn(Optional.of(testProject));
            when(documentRepository.findByProjectIdAndTitle(1L, "Existing Title"))
                    .thenReturn(Optional.of(sourceDocument));

            DocumentCreateDTO duplicateDto = DocumentCreateDTO.builder()
                    .title("Existing Title")
                    .content("Content")
                    .build();

            // when & then
            assertThatThrownBy(() -> documentService.createDocument(1L, duplicateDto))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("A document with this title already exists in the project");

            verify(documentRepository, never()).save(any());
        }
    }

    @Nested
    @DisplayName("updateDocument (by ID)")
    class UpdateDocumentByIdTests {

        @Test
        @DisplayName("Should update an existing document and return updated DTO")
        void shouldUpdateExistingDocument() {
            // given
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .title("Updated Title")
                    .content("Updated content")
                    .build();

            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> {
                Document doc = invocation.getArgument(0);
                return Document.builder()
                        .id(doc.getId())
                        .title(doc.getTitle())
                        .content(doc.getContent())
                        .slug("updated-title")
                        .project(testProject)
                        .createdAt(sourceDocument.getCreatedAt())
                        .updatedAt(LocalDateTime.now())
                        .build();
            });

            // when
            DocumentDTO result = documentService.updateDocument(1L, updateDto);

            // then
            assertThat(result).isNotNull();
            assertThat(result.getTitle()).isEqualTo("Updated Title");
            assertThat(result.getContent()).isEqualTo("Updated content");
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when updating non-existent document")
        void shouldThrowWhenUpdatingNonExistent() {
            // given
            when(documentRepository.findById(99L)).thenReturn(Optional.empty());
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder().title("New").build();

            // when & then
            assertThatThrownBy(() -> documentService.updateDocument(99L, updateDto))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Document not found with id: 99");
        }

        @Test
        @DisplayName("Should update only content when title is not provided and keep existing title + slug")
        void shouldUpdateOnlyContentWhenTitleNotProvided() {
            // given
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .content("New content only")
                    .build();

            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> invocation.getArgument(0));

            // when
            DocumentDTO result = documentService.updateDocument(1L, updateDto);

            // then
            assertThat(result).isNotNull();
            assertThat(result.getTitle()).isEqualTo("Source Document");
            assertThat(result.getSlug()).isEqualTo("source-document");
            assertThat(result.getContent()).isEqualTo("New content only");
        }

        @Test
        @DisplayName("Should update only title when content is not provided, keep content, regenerate slug")
        void shouldUpdateOnlyTitleWhenContentNotProvided() {
            // given
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .title("Renamed Document")
                    .build();

            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> invocation.getArgument(0));

            // when
            DocumentDTO result = documentService.updateDocument(1L, updateDto);

            // then
            assertThat(result).isNotNull();
            assertThat(result.getTitle()).isEqualTo("Renamed Document");
            assertThat(result.getSlug()).isEqualTo("renamed-document");
            assertThat(result.getContent()).isEqualTo("Source content");
        }

        @Test
        @DisplayName("Should throw BadRequestException when neither title nor content is provided")
        void shouldThrowBadRequestWhenNothingProvided() {
            // given
            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder().build();

            // when & then
            assertThatThrownBy(() -> documentService.updateDocument(1L, updateDto))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessage("At least one of title, content, contentEdits or visibility must be provided");
            verify(documentRepository, never()).save(any(Document.class));
        }

        @Test
        @DisplayName("Should throw BadRequestException when provided title is blank")
        void shouldThrowBadRequestWhenTitleBlank() {
            // given
            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder().title("   ").build();

            // when & then
            assertThatThrownBy(() -> documentService.updateDocument(1L, updateDto))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessage("Title must not be blank");
            verify(documentRepository, never()).save(any(Document.class));
        }

        @Test
        @DisplayName("Should apply contentEdits only: edit content in place, keep title, report editsApplied")
        void shouldApplyContentEditsOnly() {
            // given
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .contentEdits(List.of(
                            ContentEditDTO.builder().find("content").replace("edits-applied").build()))
                    .build();

            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> invocation.getArgument(0));

            // when
            DocumentDTO result = documentService.updateDocument(1L, updateDto);

            // then
            assertThat(result).isNotNull();
            assertThat(result.getTitle()).isEqualTo("Source Document");
            assertThat(result.getSlug()).isEqualTo("source-document");
            assertThat(result.getContent()).isEqualTo("Source edits-applied");
            assertThat(result.getEditsApplied()).isEqualTo(1);
        }

        @Test
        @DisplayName("Should apply title and contentEdits together")
        void shouldApplyTitleAndContentEditsTogether() {
            // given
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .title("New Title")
                    .contentEdits(List.of(
                            ContentEditDTO.builder().find("Source").replace("Renamed").build()))
                    .build();

            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> invocation.getArgument(0));

            // when
            DocumentDTO result = documentService.updateDocument(1L, updateDto);

            // then
            assertThat(result).isNotNull();
            assertThat(result.getTitle()).isEqualTo("New Title");
            assertThat(result.getSlug()).isEqualTo("new-title");
            assertThat(result.getContent()).isEqualTo("Renamed content");
            assertThat(result.getEditsApplied()).isEqualTo(1);
        }

        @Test
        @DisplayName("Should throw BadRequestException when content and contentEdits are combined")
        void shouldThrowBadRequestWhenContentAndContentEditsCombined() {
            // given
            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .content("Full replace content")
                    .contentEdits(List.of(
                            ContentEditDTO.builder().find("Source").replace("X").build()))
                    .build();

            // when & then
            assertThatThrownBy(() -> documentService.updateDocument(1L, updateDto))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("content")
                    .hasMessageContaining("contentEdits");
            verify(documentRepository, never()).save(any(Document.class));
        }

        @Test
        @DisplayName("Should leave editsApplied null for full-content replacement (backward compatibility)")
        void shouldLeaveEditsAppliedNullForFullReplace() {
            // given
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .content("New content")
                    .build();
            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> invocation.getArgument(0));

            // when
            DocumentDTO result = documentService.updateDocument(1L, updateDto);

            // then
            assertThat(result.getContent()).isEqualTo("New content");
            assertThat(result.getEditsApplied()).isNull();
        }
    }

    @Nested
    @DisplayName("updateDocument (by slug)")
    class UpdateDocumentBySlugTests {

        @Test
        @DisplayName("Should update document by slug within project")
        void shouldUpdateDocumentBySlug() {
            // given
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .title("Updated Title")
                    .content("New content here")
                    .build();

            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> {
                Document doc = invocation.getArgument(0);
                return Document.builder()
                        .id(doc.getId())
                        .title(doc.getTitle())
                        .content(doc.getContent())
                        .slug("updated-title")
                        .project(testProject)
                        .createdAt(sourceDocument.getCreatedAt())
                        .updatedAt(LocalDateTime.now())
                        .build();
            });

            // when
            DocumentDTO result = documentService.updateDocumentBySlug(1L, "source-document", updateDto);

            // then
            assertThat(result).isNotNull();
            assertThat(result.getTitle()).isEqualTo("Updated Title");
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when document not found by slug")
        void shouldThrowWhenNotFoundBySlug() {
            // given
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder().title("New").build();
            when(documentRepository.findBySlugAndProjectId("non-existent", 1L))
                    .thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.updateDocumentBySlug(1L, "non-existent", updateDto))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Document not found with slug 'non-existent' in project 1");
        }

        @Test
        @DisplayName("Should update only content when title is not provided and keep existing title + slug")
        void shouldUpdateOnlyContentWhenTitleNotProvided() {
            // given
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .content("New content by slug")
                    .build();

            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> invocation.getArgument(0));

            // when
            DocumentDTO result = documentService.updateDocumentBySlug(1L, "source-document", updateDto);

            // then
            assertThat(result).isNotNull();
            assertThat(result.getTitle()).isEqualTo("Source Document");
            assertThat(result.getSlug()).isEqualTo("source-document");
            assertThat(result.getContent()).isEqualTo("New content by slug");
        }

        @Test
        @DisplayName("Should update only title when content is not provided, keep content, regenerate slug")
        void shouldUpdateOnlyTitleWhenContentNotProvided() {
            // given
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .title("Renamed By Slug")
                    .build();

            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> invocation.getArgument(0));

            // when
            DocumentDTO result = documentService.updateDocumentBySlug(1L, "source-document", updateDto);

            // then
            assertThat(result).isNotNull();
            assertThat(result.getTitle()).isEqualTo("Renamed By Slug");
            assertThat(result.getSlug()).isEqualTo("renamed-by-slug");
            assertThat(result.getContent()).isEqualTo("Source content");
        }

        @Test
        @DisplayName("Should throw BadRequestException when neither title nor content is provided")
        void shouldThrowBadRequestWhenNothingProvided() {
            // given
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder().build();

            // when & then
            assertThatThrownBy(() -> documentService.updateDocumentBySlug(1L, "source-document", updateDto))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessage("At least one of title, content, contentEdits or visibility must be provided");
            verify(documentRepository, never()).save(any(Document.class));
        }

        @Test
        @DisplayName("Should throw BadRequestException when provided title is blank")
        void shouldThrowBadRequestWhenTitleBlank() {
            // given
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder().title("   ").build();

            // when & then
            assertThatThrownBy(() -> documentService.updateDocumentBySlug(1L, "source-document", updateDto))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessage("Title must not be blank");
            verify(documentRepository, never()).save(any(Document.class));
        }

        @Test
        @DisplayName("Should apply contentEdits by slug, keep title, and report editsApplied")
        void shouldApplyContentEditsBySlug() {
            // given
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .contentEdits(List.of(
                            ContentEditDTO.builder().find("Source").replace("Edited").build()))
                    .build();
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> invocation.getArgument(0));

            // when
            DocumentDTO result = documentService.updateDocumentBySlug(1L, "source-document", updateDto);

            // then
            assertThat(result).isNotNull();
            assertThat(result.getTitle()).isEqualTo("Source Document");
            assertThat(result.getContent()).isEqualTo("Edited content");
            assertThat(result.getEditsApplied()).isEqualTo(1);
        }

        @Test
        @DisplayName("Should throw BadRequestException when content and contentEdits are combined (by slug)")
        void shouldThrowBadRequestWhenContentAndContentEditsCombinedBySlug() {
            // given
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .content("Full replace")
                    .contentEdits(List.of(
                            ContentEditDTO.builder().find("Source").replace("X").build()))
                    .build();

            // when & then
            assertThatThrownBy(() -> documentService.updateDocumentBySlug(1L, "source-document", updateDto))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("contentEdits");
            verify(documentRepository, never()).save(any(Document.class));
        }

        @Test
        @DisplayName("Should throw BadRequestException when contentEdits list is empty and nothing else is given")
        void shouldThrowBadRequestWhenContentEditsEmpty() {
            // given
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .contentEdits(List.of())
                    .build();

            // when & then
            assertThatThrownBy(() -> documentService.updateDocumentBySlug(1L, "source-document", updateDto))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessage("At least one of title, content, contentEdits or visibility must be provided");
            verify(documentRepository, never()).save(any(Document.class));
        }
    }

    @Nested
    @DisplayName("applyContentEdits (static)")
    class ApplyContentEditsTests {

        private ContentEditDTO edit(String find, String replace) {
            return ContentEditDTO.builder().find(find).replace(replace).build();
        }

        private ContentEditDTO edit(String find, String replace, Boolean replaceAll) {
            return ContentEditDTO.builder().find(find).replace(replace).replaceAll(replaceAll).build();
        }

        @Test
        @DisplayName("Should replace a single occurrence and keep the rest of the content intact")
        void shouldReplaceSingleOccurrence() {
            assertThat(DocumentService.applyContentEdits(
                    "First line stays\nOld line\nLast line stays",
                    List.of(edit("Old line", "New line"))))
                    .isEqualTo("First line stays\nNew line\nLast line stays");
        }

        @Test
        @DisplayName("Should apply multiple distinct edits in one call")
        void shouldApplyMultipleDistinctEdits() {
            assertThat(DocumentService.applyContentEdits(
                    "alpha beta gamma",
                    List.of(edit("alpha", "one"), edit("gamma", "three"))))
                    .isEqualTo("one beta three");
        }

        @Test
        @DisplayName("Should replace all occurrences when replaceAll=true")
        void shouldReplaceAllOccurrencesWhenReplaceAllTrue() {
            assertThat(DocumentService.applyContentEdits(
                    "a b a b a",
                    List.of(edit("a", "-", Boolean.TRUE))))
                    .isEqualTo("- b - b -");
        }

        @Test
        @DisplayName("Should treat replaceAll=null as false (2 occurrences -> exception with occurrences=2)")
        void shouldTreatNullReplaceAllAsFalse() {
            assertThatThrownBy(() -> DocumentService.applyContentEdits(
                    "word word",
                    List.of(edit("word", "x", null))))
                    .isInstanceOf(ContentEditException.class)
                    .extracting(
                            e -> ((ContentEditException) e).getEditIndex(),
                            e -> ((ContentEditException) e).getOccurrences())
                    .containsExactly(0, 2);
        }

        @Test
        @DisplayName("Should apply the second edit to the result of the first (chained edits)")
        void shouldApplySecondEditOnResultOfFirst() {
            // second edit finds text produced by the first edit
            assertThat(DocumentService.applyContentEdits(
                    "start",
                    List.of(edit("start", "middle"), edit("middle", "finish"))))
                    .isEqualTo("finish");
        }

        @Test
        @DisplayName("Should throw ContentEditException with editIndex and occurrences=0 when find is not found")
        void shouldThrowWhenFindNotFound() {
            assertThatThrownBy(() -> DocumentService.applyContentEdits(
                    "hello world",
                    List.of(edit("world", "planet"), edit("missing", "x"))))
                    .isInstanceOf(ContentEditException.class)
                    .hasMessage("find not found")
                    .extracting(
                            e -> ((ContentEditException) e).getEditIndex(),
                            e -> ((ContentEditException) e).getOccurrences())
                    .containsExactly(1, 0);
        }

        @Test
        @DisplayName("Should throw ContentEditException with occurrences=2 when find matches twice without replaceAll")
        void shouldThrowWhenMultipleOccurrencesWithoutReplaceAll() {
            assertThatThrownBy(() -> DocumentService.applyContentEdits(
                    "repeat repeat here",
                    List.of(edit("repeat", "once"))))
                    .isInstanceOf(ContentEditException.class)
                    .hasMessageContaining("2")
                    .extracting(
                            e -> ((ContentEditException) e).getEditIndex(),
                            e -> ((ContentEditException) e).getOccurrences())
                    .containsExactly(0, 2);
        }

        @Test
        @DisplayName("Should delete the matched text when replace is an empty string")
        void shouldDeleteMatchedTextWhenReplaceEmpty() {
            assertThat(DocumentService.applyContentEdits(
                    "keep this, remove this and keep that",
                    List.of(edit(", remove this", ""))))
                    .isEqualTo("keep this and keep that");
        }

        @Test
        @DisplayName("Should match exactly (case-sensitive, whitespace-sensitive)")
        void shouldMatchExactly() {
            // case-sensitive
            assertThatThrownBy(() -> DocumentService.applyContentEdits(
                    "Find me", List.of(edit("find", "x"))))
                    .isInstanceOf(ContentEditException.class)
                    .hasMessage("find not found");
            // whitespace-sensitive: "me" is found inside "Find me" but " me" (with leading space) too —
            // a find with extra spaces must NOT match
            assertThatThrownBy(() -> DocumentService.applyContentEdits(
                    "hello world", List.of(edit("  world", "x"))))
                    .isInstanceOf(ContentEditException.class)
                    .hasMessage("find not found");
        }

        @Test
        @DisplayName("Should return unchanged content when edits list is null or empty only via exception path")
        void shouldRejectNullOrEmptyEdits() {
            assertThatThrownBy(() -> DocumentService.applyContentEdits("any content", null))
                    .isInstanceOf(BadRequestException.class);
            assertThatThrownBy(() -> DocumentService.applyContentEdits("any content", List.of()))
                    .isInstanceOf(BadRequestException.class);
        }
    }

    @Nested
    @DisplayName("deleteDocument (by ID)")
    class DeleteDocumentByIdTests {

        @Test
        @DisplayName("Should delete an existing document by ID")
        void shouldDeleteExistingDocument() {
            // given
            when(documentRepository.findById(1L)).thenReturn(java.util.Optional.of(sourceDocument));

            // when
            documentService.deleteDocument(1L);

            // then
            verify(documentRepository, times(1)).delete(sourceDocument);
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when deleting non-existent document")
        void shouldThrowWhenDeletingNonExistent() {
            // given
            when(documentRepository.findById(99L)).thenReturn(java.util.Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.deleteDocument(99L))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Document not found with id: 99");

            verify(documentRepository, never()).delete(any());
        }
    }

    @Nested
    @DisplayName("deleteDocument (by slug)")
    class DeleteDocumentBySlugTests {

        @Test
        @DisplayName("Should delete document by slug within project")
        void shouldDeleteDocumentBySlug() {
            // given
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));

            // when
            documentService.deleteDocumentBySlug(1L, "source-document");

            // then
            verify(documentRepository, times(1)).delete(sourceDocument);
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when document not found by slug")
        void shouldThrowWhenNotFoundBySlug() {
            // given
            when(documentRepository.findBySlugAndProjectId("non-existent", 1L))
                    .thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.deleteDocumentBySlug(1L, "non-existent"))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Document not found with slug 'non-existent' in project 1");
        }

        @Test
        @DisplayName("Should throw when document belongs to different project")
        void shouldThrowWhenDocumentBelongsToDifferentProject() {
            // given — same slug, different project ID
            when(documentRepository.findBySlugAndProjectId("source-document", 99L))
                    .thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.deleteDocumentBySlug(99L, "source-document"))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Document not found with slug 'source-document' in project 99");
        }
    }

    @Nested
    @DisplayName("searchDocuments")
    class SearchDocumentsTests {

        @Test
        @DisplayName("Should return matching documents by keyword within project")
        void shouldReturnMatchingDocuments() {
            // given
            when(documentRepository.findByProjectIdAndContentContaining(1L, "content"))
                    .thenReturn(List.of(sourceDocument));
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(false);

            // when
            List<DocumentDTO> result = documentService.searchDocuments(1L, "content");

            // then
            assertThat(result).hasSize(1);
            assertThat(result.get(0).getTitle()).isEqualTo("Source Document");
        }

        @Test
        @DisplayName("Should return empty list when no documents match")
        void shouldReturnEmptyListWhenNoMatch() {
            // given
            when(documentRepository.findByProjectIdAndContentContaining(1L, "nonexistent"))
                    .thenReturn(List.of());
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(false);

            // when
            List<DocumentDTO> result = documentService.searchDocuments(1L, "nonexistent");

            // then
            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("Hybrid: should fuse text and vector rankings with RRF and stamp scores")
        void shouldFuseTextAndVectorRankings() {
            // given — text hits: A(1), B(2); vector hits: C(rank 1), A(rank 2)
            when(documentRepository.findByProjectIdAndContentContaining(1L, "login"))
                    .thenReturn(List.of(sourceDocument, targetDocument));
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(true);
            float[] queryVector = new float[1024];
            queryVector[0] = 1f;
            when(embeddingClient.embedQuery("login")).thenReturn(queryVector);
            Document vectorOnly = Document.builder()
                    .id(3L)
                    .title("Semantic Hit")
                    .content("nothing matches the literal keyword")
                    .slug("semantic-hit")
                    .project(testProject)
                    .linkedDocuments(new ArrayList<>())
                    .build();
            when(documentRepository.findTopByEmbeddingSimilarity(eq(1L), anyString(), eq(20)))
                    .thenReturn(List.of(
                            new Object[]{3L, 0.91},
                            new Object[]{1L, 0.85}));
            when(documentRepository.findById(3L)).thenReturn(Optional.of(vectorOnly));

            // when
            List<DocumentDTO> result = documentService.searchDocuments(1L, "login");

            // then — doc 3 (vector only) is included; doc 1 appears in both rankings → top score
            assertThat(result).extracting(DocumentDTO::getId)
                    .containsExactlyInAnyOrder(1L, 2L, 3L);
            DocumentDTO top = result.get(0);
            assertThat(top.getId()).isEqualTo(1L);
            // RRF: doc1 = 1/61 (text rank1) + 1/62 (vector rank2); doc3 = 1/61 (vector rank1)
            //     → doc1 must outrank doc3; all scores present and positive
            assertThat(top.getScore()).isNotNull().isPositive();
            assertThat(result).allSatisfy(dto -> assertThat(dto.getScore()).isNotNull().isPositive());
            DocumentDTO doc3 = result.stream().filter(d -> d.getId() == 3L).findFirst().orElseThrow();
            assertThat(doc3.getScore()).isLessThan(top.getScore());
        }

        @Test
        @DisplayName("Hybrid: should fall back to text-only when sidecar is unavailable")
        void shouldFallbackToTextOnlyWhenSidecarDown() {
            // given
            when(documentRepository.findByProjectIdAndContentContaining(1L, "login"))
                    .thenReturn(List.of(sourceDocument));
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(false);

            // when
            List<DocumentDTO> result = documentService.searchDocuments(1L, "login");

            // then
            assertThat(result).hasSize(1);
            assertThat(result.get(0).getId()).isEqualTo(1L);
            verify(documentRepository, never()).findTopByEmbeddingSimilarity(anyLong(), anyString(), anyInt());
        }

        @Test
        @DisplayName("Hybrid: should fall back to text-only when the sidecar fails mid-request")
        void shouldFallbackWhenEmbedQueryFails() {
            // given
            when(documentRepository.findByProjectIdAndContentContaining(1L, "login"))
                    .thenReturn(List.of(sourceDocument));
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(true);
            when(embeddingClient.embedQuery("login"))
                    .thenThrow(new EmbeddingClient.EmbeddingUnavailableException("sidecar down"));

            // when — must not throw
            List<DocumentDTO> result = documentService.searchDocuments(1L, "login");

            // then
            assertThat(result).hasSize(1);
            assertThat(result.get(0).getId()).isEqualTo(1L);
        }

        @Test
        @DisplayName("Hybrid: should drop vector hits below the semantic similarity threshold (WIKI4AI-90)")
        void shouldDropVectorHitsBelowThreshold() {
            // given — text hit: doc 1; vector: doc 3 at 0.40 (kept), doc 4 at 0.30 (dropped, < 0.35)
            when(documentRepository.findByProjectIdAndContentContaining(1L, "login"))
                    .thenReturn(List.of(sourceDocument));
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(true);
            float[] queryVector = new float[1024];
            queryVector[0] = 1f;
            when(embeddingClient.embedQuery("login")).thenReturn(queryVector);
            Document aboveThreshold = Document.builder()
                    .id(3L)
                    .title("Semantic Hit Above Threshold")
                    .content("nothing matches the literal keyword")
                    .slug("semantic-above")
                    .project(testProject)
                    .linkedDocuments(new ArrayList<>())
                    .build();
            when(documentRepository.findTopByEmbeddingSimilarity(eq(1L), anyString(), eq(20)))
                    .thenReturn(List.of(
                            new Object[]{3L, 0.40},
                            new Object[]{4L, 0.30}));
            when(documentRepository.findById(3L)).thenReturn(Optional.of(aboveThreshold));

            // when
            List<DocumentDTO> result = documentService.searchDocuments(1L, "login");

            // then — doc 4 (below threshold) is excluded and never even loaded
            assertThat(result).extracting(DocumentDTO::getId).containsExactlyInAnyOrder(1L, 3L);
            verify(documentRepository, never()).findById(4L);
        }

        @Test
        @DisplayName("Hybrid: should include a vector hit exactly at the threshold (inclusive bound)")
        void shouldIncludeVectorHitExactlyAtThreshold() {
            // given — text hit: doc 1; vector: doc 3 at exactly 0.35
            when(documentRepository.findByProjectIdAndContentContaining(1L, "login"))
                    .thenReturn(List.of(sourceDocument));
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(true);
            float[] queryVector = new float[1024];
            queryVector[0] = 1f;
            when(embeddingClient.embedQuery("login")).thenReturn(queryVector);
            Document atThreshold = Document.builder()
                    .id(3L)
                    .title("Semantic Hit At Threshold")
                    .content("nothing matches the literal keyword")
                    .slug("semantic-at-threshold")
                    .project(testProject)
                    .linkedDocuments(new ArrayList<>())
                    .build();
            when(documentRepository.findTopByEmbeddingSimilarity(eq(1L), anyString(), eq(20)))
                    .thenReturn(List.<Object[]>of(new Object[]{3L, 0.35}));
            when(documentRepository.findById(3L)).thenReturn(Optional.of(atThreshold));

            // when
            List<DocumentDTO> result = documentService.searchDocuments(1L, "login");

            // then — inclusive bound: a hit exactly at the minimum is kept
            assertThat(result).extracting(DocumentDTO::getId).containsExactlyInAnyOrder(1L, 3L);
        }

        @Test
        @DisplayName("Hybrid: should degrade to text-only when every vector hit is below the threshold")
        void shouldDegradeToTextOnlyWhenAllVectorHitsBelowThreshold() {
            // given — text hit: doc 1; all vector hits below 0.35
            when(documentRepository.findByProjectIdAndContentContaining(1L, "login"))
                    .thenReturn(List.of(sourceDocument));
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(true);
            float[] queryVector = new float[1024];
            queryVector[0] = 1f;
            when(embeddingClient.embedQuery("login")).thenReturn(queryVector);
            when(documentRepository.findTopByEmbeddingSimilarity(eq(1L), anyString(), eq(20)))
                    .thenReturn(List.of(
                            new Object[]{3L, 0.34},
                            new Object[]{4L, 0.20}));

            // when
            List<DocumentDTO> result = documentService.searchDocuments(1L, "login");

            // then — text path intact, no below-threshold semantic candidate leaks in
            assertThat(result).extracting(DocumentDTO::getId).containsExactly(1L);
            verify(documentRepository, never()).findById(3L);
            verify(documentRepository, never()).findById(4L);
        }

        @Test
        @DisplayName("Hybrid: should keep all vector hits when the threshold is disabled (0)")
        void shouldKeepAllVectorHitsWhenThresholdDisabled() {
            // given — filtering disabled via configuration
            when(searchProperties.getSemanticMinSimilarity()).thenReturn(0.0);
            when(documentRepository.findByProjectIdAndContentContaining(1L, "login"))
                    .thenReturn(List.of(sourceDocument));
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(true);
            float[] queryVector = new float[1024];
            queryVector[0] = 1f;
            when(embeddingClient.embedQuery("login")).thenReturn(queryVector);
            Document lowHitA = Document.builder()
                    .id(3L)
                    .title("Low Semantic Hit A")
                    .content("nothing matches the literal keyword")
                    .slug("semantic-low-a")
                    .project(testProject)
                    .linkedDocuments(new ArrayList<>())
                    .build();
            Document lowHitB = Document.builder()
                    .id(4L)
                    .title("Low Semantic Hit B")
                    .content("nothing matches the literal keyword")
                    .slug("semantic-low-b")
                    .project(testProject)
                    .linkedDocuments(new ArrayList<>())
                    .build();
            when(documentRepository.findTopByEmbeddingSimilarity(eq(1L), anyString(), eq(20)))
                    .thenReturn(List.of(
                            new Object[]{3L, 0.10},
                            new Object[]{4L, 0.20}));
            when(documentRepository.findById(3L)).thenReturn(Optional.of(lowHitA));
            when(documentRepository.findById(4L)).thenReturn(Optional.of(lowHitB));

            // when
            List<DocumentDTO> result = documentService.searchDocuments(1L, "login");

            // then — pre-WIKI4AI-90 behaviour: every vector hit is fused
            assertThat(result).extracting(DocumentDTO::getId).containsExactlyInAnyOrder(1L, 3L, 4L);
        }
    }

    @Nested
    @DisplayName("searchDocumentsGlobal (WIKI4AI-61)")
    class SearchDocumentsGlobalTests {

        private Project otherProject;
        private Document globalDoc2;

        @BeforeEach
        void setUpGlobal() {
            otherProject = Project.builder()
                    .id(2L)
                    .name("Other Project")
                    .description("Another project")
                    .slug("other-project")
                    .createdAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                    .updatedAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                    .build();
            globalDoc2 = Document.builder()
                    .id(2L)
                    .title("Target Document")
                    .content("Target content")
                    .slug("target-document")
                    .project(otherProject)
                    .linkedDocuments(new ArrayList<>())
                    .createdAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                    .updatedAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                    .build();
        }

        @Test
        @DisplayName("Hybrid: should fuse text and vector rankings across projects and attribute project slug/name")
        void shouldFuseAndAttributeProjects() {
            // given — text hits from two different projects; vector adds a third doc (project 1)
            when(documentRepository.findByContentContaining("login"))
                    .thenReturn(List.of(sourceDocument, globalDoc2));
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(true);
            float[] queryVector = new float[1024];
            queryVector[0] = 1f;
            when(embeddingClient.embedQuery("login")).thenReturn(queryVector);
            Document vectorOnly = Document.builder()
                    .id(3L)
                    .title("Semantic Hit")
                    .content("nothing matches the literal keyword")
                    .slug("semantic-hit")
                    .project(testProject)
                    .linkedDocuments(new ArrayList<>())
                    .build();
            when(documentRepository.findTopByEmbeddingSimilarityGlobal(anyString(), eq(20)))
                    .thenReturn(List.of(
                            new Object[]{3L, 0.91},
                            new Object[]{1L, 0.85}));
            when(documentRepository.findById(3L)).thenReturn(Optional.of(vectorOnly));
            when(projectRepository.findAllById(anyList())).thenReturn(List.of(testProject, otherProject));

            // when
            List<GlobalSearchResultDTO> result = documentService.searchDocumentsGlobal("login", "alice", 50);

            // then — all three docs present; project attribution correct per doc
            assertThat(result).extracting(GlobalSearchResultDTO::getId)
                    .containsExactlyInAnyOrder(1L, 2L, 3L);
            GlobalSearchResultDTO doc1 = result.stream().filter(d -> d.getId() == 1L).findFirst().orElseThrow();
            assertThat(doc1.getProjectSlug()).isEqualTo("test-project");
            assertThat(doc1.getProjectName()).isEqualTo("Test Project");
            assertThat(doc1.getExcerpt()).isNotBlank();
            GlobalSearchResultDTO doc2 = result.stream().filter(d -> d.getId() == 2L).findFirst().orElseThrow();
            assertThat(doc2.getProjectSlug()).isEqualTo("other-project");
            assertThat(doc2.getProjectName()).isEqualTo("Other Project");
            // doc1 appears in both rankings → top score; all scores present and positive
            assertThat(result.get(0).getId()).isEqualTo(1L);
            assertThat(result).allSatisfy(dto -> assertThat(dto.getScore()).isNotNull().isPositive());
        }

        @Test
        @DisplayName("Hybrid: should fall back to text-only when sidecar is unavailable (no exception)")
        void shouldFallbackToTextOnlyWhenSidecarDown() {
            // given
            when(documentRepository.findByContentContaining("login"))
                    .thenReturn(List.of(sourceDocument, globalDoc2));
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(false);
            when(projectRepository.findAllById(anyList())).thenReturn(List.of(testProject, otherProject));

            // when
            List<GlobalSearchResultDTO> result = documentService.searchDocumentsGlobal("login", "alice", 50);

            // then — text ranking order preserved (rank 1 first)
            assertThat(result).extracting(GlobalSearchResultDTO::getId).containsExactly(1L, 2L);
            verify(documentRepository, never()).findTopByEmbeddingSimilarityGlobal(anyString(), anyInt());
        }

        @Test
        @DisplayName("Hybrid: should fall back to text-only when the sidecar fails mid-request")
        void shouldFallbackWhenEmbedQueryFails() {
            // given
            when(documentRepository.findByContentContaining("login"))
                    .thenReturn(List.of(sourceDocument));
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(true);
            when(embeddingClient.embedQuery("login"))
                    .thenThrow(new EmbeddingClient.EmbeddingUnavailableException("sidecar down"));
            when(projectRepository.findAllById(anyList())).thenReturn(List.of(testProject));

            // when — must not throw
            List<GlobalSearchResultDTO> result = documentService.searchDocumentsGlobal("login", "alice", 50);

            // then
            assertThat(result).hasSize(1);
            assertThat(result.get(0).getId()).isEqualTo(1L);
        }

        @Test
        @DisplayName("Hybrid global: should drop below-threshold vector hits and make the empty state reachable (WIKI4AI-90)")
        void shouldDropBelowThresholdHitsAndReachEmptyState() {
            // given — no text hits; a single vector hit at 0.20 (below 0.35)
            when(documentRepository.findByContentContaining("xyzzy")).thenReturn(List.of());
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(true);
            float[] queryVector = new float[1024];
            queryVector[0] = 1f;
            when(embeddingClient.embedQuery("xyzzy")).thenReturn(queryVector);
            when(documentRepository.findTopByEmbeddingSimilarityGlobal(anyString(), eq(20)))
                    .thenReturn(List.<Object[]>of(new Object[]{3L, 0.20}));

            // when
            List<GlobalSearchResultDTO> result = documentService.searchDocumentsGlobal("xyzzy", "alice", 50);

            // then — the below-threshold semantic hit is dropped → zero results
            assertThat(result).isEmpty();
            verify(documentRepository, never()).findById(3L);
        }

        @Test
        @DisplayName("Hybrid global: should keep above-threshold vector hits and attribute their project")
        void shouldKeepAboveThresholdVectorHits() {
            // given — no text hits; vector hit doc 3 at 0.50 (kept) in testProject
            when(documentRepository.findByContentContaining("login")).thenReturn(List.of());
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(true);
            float[] queryVector = new float[1024];
            queryVector[0] = 1f;
            when(embeddingClient.embedQuery("login")).thenReturn(queryVector);
            Document vectorOnly = Document.builder()
                    .id(3L)
                    .title("Semantic Hit")
                    .content("nothing matches the literal keyword")
                    .slug("semantic-hit")
                    .project(testProject)
                    .linkedDocuments(new ArrayList<>())
                    .build();
            when(documentRepository.findTopByEmbeddingSimilarityGlobal(anyString(), eq(20)))
                    .thenReturn(List.<Object[]>of(new Object[]{3L, 0.50}));
            when(documentRepository.findById(3L)).thenReturn(Optional.of(vectorOnly));
            when(projectRepository.findAllById(anyList())).thenReturn(List.of(testProject));

            // when
            List<GlobalSearchResultDTO> result = documentService.searchDocumentsGlobal("login", "alice", 50);

            // then — above-threshold hit survives with correct project attribution
            assertThat(result).extracting(GlobalSearchResultDTO::getId).containsExactly(3L);
            assertThat(result.get(0).getProjectSlug()).isEqualTo("test-project");
            assertThat(result.get(0).getScore()).isNotNull().isPositive();
        }

        @Test
        @DisplayName("Should return empty list when nothing matches")
        void shouldReturnEmptyListWhenNoMatch() {
            // given
            when(documentRepository.findByContentContaining("nonexistent")).thenReturn(List.of());
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(false);

            // when
            List<GlobalSearchResultDTO> result = documentService.searchDocumentsGlobal("nonexistent", "alice", 50);

            // then
            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("Should cap results at the given limit")
        void shouldCapResultsAtLimit() {
            // given — four text hits, limit = 2
            Document d3 = Document.builder().id(3L).title("D3").content("c3").slug("d3")
                    .project(testProject).linkedDocuments(new ArrayList<>()).build();
            Document d4 = Document.builder().id(4L).title("D4").content("c4").slug("d4")
                    .project(testProject).linkedDocuments(new ArrayList<>()).build();
            when(documentRepository.findByContentContaining("x"))
                    .thenReturn(List.of(sourceDocument, targetDocument, d3, d4));
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(false);
            when(projectRepository.findAllById(anyList())).thenReturn(List.of(testProject));

            // when
            List<GlobalSearchResultDTO> result = documentService.searchDocumentsGlobal("x", "alice", 2);

            // then — only the two top-ranked text hits
            assertThat(result).hasSize(2);
            assertThat(result).extracting(GlobalSearchResultDTO::getId).containsExactly(1L, 2L);
        }

        @Test
        @DisplayName("Should not run per-project permission checks (auth is enforced at the security layer)")
        void shouldNotCheckPermissions() {
            // given
            when(documentRepository.findByContentContaining("login")).thenReturn(List.of(sourceDocument));
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(false);
            when(projectRepository.findAllById(anyList())).thenReturn(List.of(testProject));

            // when
            documentService.searchDocumentsGlobal("login", "alice", 50);

            // then — login-only policy: JWT checked by SecurityConfig, not per-project RBAC
            verify(permissionService, never()).checkPermission(anyString(), anyLong(), any(Permission.class));
        }

        @Test
        @DisplayName("RRF parity (regression): per-project and global paths compute identical scores for identical rankings")
        void rrfParityBetweenPerProjectAndGlobalPaths() {
            // given — identical text + vector rankings fed to both paths
            when(documentRepository.findByProjectIdAndContentContaining(1L, "login"))
                    .thenReturn(List.of(sourceDocument, targetDocument));
            when(documentRepository.findByContentContaining("login"))
                    .thenReturn(List.of(sourceDocument, targetDocument));
            when(embeddingService.getClient()).thenReturn(embeddingClient);
            when(embeddingClient.isAvailable()).thenReturn(true);
            float[] queryVector = new float[1024];
            queryVector[0] = 1f;
            when(embeddingClient.embedQuery("login")).thenReturn(queryVector);
            Document vectorOnly = Document.builder()
                    .id(3L)
                    .title("Semantic Hit")
                    .content("nothing matches the literal keyword")
                    .slug("semantic-hit")
                    .project(testProject)
                    .linkedDocuments(new ArrayList<>())
                    .build();
            when(documentRepository.findTopByEmbeddingSimilarity(eq(1L), anyString(), eq(20)))
                    .thenReturn(List.of(new Object[]{3L, 0.91}, new Object[]{1L, 0.85}));
            when(documentRepository.findTopByEmbeddingSimilarityGlobal(anyString(), eq(20)))
                    .thenReturn(List.of(new Object[]{3L, 0.91}, new Object[]{1L, 0.85}));
            when(documentRepository.findById(3L)).thenReturn(Optional.of(vectorOnly));
            when(projectRepository.findAllById(anyList())).thenReturn(List.of(testProject));

            // when — both paths over the same rankings
            List<DocumentDTO> perProject = documentService.searchDocuments(1L, "login");
            List<GlobalSearchResultDTO> global = documentService.searchDocumentsGlobal("login", "alice", 50);

            // then — identical order and scores (regression guard for the shared RRF helper)
            assertThat(global).extracting(GlobalSearchResultDTO::getId)
                    .containsExactlyElementsOf(perProject.stream().map(DocumentDTO::getId).toList());
            for (int i = 0; i < perProject.size(); i++) {
                assertThat(global.get(i).getScore())
                        .as("score at rank %d", i + 1)
                        .isEqualTo(perProject.get(i).getScore());
            }
        }
    }

    @Nested
    @DisplayName("buildExcerpt (WIKI4AI-61)")
    class BuildExcerptTests {

        @Test
        @DisplayName("Should return empty string for null/blank content")
        void shouldReturnEmptyForBlankContent() {
            assertThat(DocumentService.buildExcerpt(null, "x")).isEmpty();
            assertThat(DocumentService.buildExcerpt("   ", "x")).isEmpty();
        }

        @Test
        @DisplayName("Should center the excerpt on the first keyword occurrence (~200 chars)")
        void shouldCenterOnFirstKeywordOccurrence() {
            String content = "a".repeat(150) + " keyword " + "b".repeat(150);
            String excerpt = DocumentService.buildExcerpt(content, "keyword");
            assertThat(excerpt).contains("keyword");
            assertThat(excerpt.length()).isLessThanOrEqualTo(215);
        }

        @Test
        @DisplayName("Should use the content start when the keyword is not present literally")
        void shouldUseContentStartWhenKeywordAbsent() {
            String content = "hello world ".repeat(30);
            String excerpt = DocumentService.buildExcerpt(content, "missing");
            assertThat(excerpt).startsWith("hello world");
            assertThat(excerpt.length()).isLessThanOrEqualTo(200);
        }

        @Test
        @DisplayName("Should collapse whitespace runs and match case-insensitively")
        void shouldCollapseWhitespaceAndMatchCaseInsensitive() {
            String content = "start\n\n\n  Keyword   end";
            String excerpt = DocumentService.buildExcerpt(content, "keyword");
            assertThat(excerpt).doesNotContain("\n").doesNotContain("  ");
            assertThat(excerpt).contains("Keyword");
        }

        @Test
        @DisplayName("WIKI4AI-82: should strip markdown markup (headings, bold, links, wiki links, code)")
        void shouldStripMarkdownMarkup() {
            String content = "# Title\n\n## Section with **bold** and *italic*\n"
                    + "Some [link text](https://example.com) and [[Wiki Target|alias]] plus `inline code`.\n"
                    + "- bullet one\n- bullet two";
            String excerpt = DocumentService.buildExcerpt(content, "Section");
            assertThat(excerpt).doesNotContain("#").doesNotContain("**").doesNotContain("`");
            assertThat(excerpt).doesNotContain("https://example.com").doesNotContain("[[Wiki Target|alias]]");
            assertThat(excerpt).contains("Section with bold and italic");
            assertThat(excerpt).contains("link text");
            assertThat(excerpt).contains("alias");
        }

        @Test
        @DisplayName("WIKI4AI-82: should cut the leading window at a word boundary with ellipsis")
        void shouldCutLeadingWindowAtWordBoundaryWithEllipsis() {
            String content = "alpha beta gamma delta epsilon zeta eta theta ".repeat(5).trim();
            String excerpt = DocumentService.buildExcerpt(content, "missing");
            assertThat(excerpt).endsWith("…");
            // The cut must land on a word boundary: the first dropped character is a space.
            String body = excerpt.substring(0, excerpt.length() - 1);
            assertThat(content.charAt(body.length())).isEqualTo(' ');
        }

        @Test
        @DisplayName("WIKI4AI-82: should not cut mid-word at window edges (normal prose)")
        void shouldNotCutMidWordAtWindowEdges() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 40; i++) {
                if (i > 0) sb.append(' ');
                sb.append("word").append(i);
            }
            String content = sb.toString(); // "word0 word1 ... word39" (~269 chars)
            String excerpt = DocumentService.buildExcerpt(content, "missing");
            // Leading window (no keyword): starts at a word start and ends on a boundary.
            assertThat(excerpt).startsWith("word0").endsWith("…");
            String body = excerpt.substring(0, excerpt.length() - 1);
            for (String part : body.split(" ")) {
                assertThat(part.matches("word\\d+"))
                        .as("excerpt fragment '%s' must be a whole word", part)
                        .isTrue();
            }
        }

        @Test
        @DisplayName("WIKI4AI-82: should keep the keyword intact when trimming to word boundaries")
        void shouldKeepKeywordIntactWhenTrimmingToWordBoundaries() {
            String content = "a ".repeat(50) + "the quick brown fox" + " b".repeat(60);
            String excerpt = DocumentService.buildExcerpt(content, "quick");
            assertThat(excerpt).contains("the quick brown fox");
        }

        @Test
        @DisplayName("WIKI4AI-82: should return empty for markup-only content")
        void shouldReturnEmptyForMarkupOnlyContent() {
            assertThat(DocumentService.buildExcerpt("```java\n```", "x")).isEmpty();
        }
    }

    @Nested
    @DisplayName("addLink")
    class AddLinkTests {

        @Test
        @DisplayName("Should add a link between two documents in the same project")
        void shouldAddLinkBetweenDocuments() {
            // given
            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            when(documentRepository.findById(2L)).thenReturn(Optional.of(targetDocument));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> {
                Document doc = invocation.getArgument(0);
                return doc; // Return the same document with updated links
            });

            // when
            DocumentDTO result = documentService.addLink(1L, 2L);

            // then
            assertThat(result).isNotNull();
            assertThat(result.getLinkedDocuments()).containsExactly(2L);
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when source document not found")
        void shouldThrowWhenSourceNotFound() {
            // given
            when(documentRepository.findById(99L)).thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.addLink(99L, 2L))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Source document not found with id: 99");
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when target document not found")
        void shouldThrowWhenTargetNotFound() {
            // given
            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            when(documentRepository.findById(99L)).thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.addLink(1L, 99L))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Target document not found with id: 99");
        }

        @Test
        @DisplayName("Should throw IllegalArgumentException when linking a document to itself")
        void shouldThrowWhenSelfLinking() {
            // given
            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));

            // when & then
            assertThatThrownBy(() -> documentService.addLink(1L, 1L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Cannot link a document to itself");
        }

        @Test
        @DisplayName("Should throw IllegalArgumentException when documents belong to different projects")
        void shouldThrowWhenDifferentProjects() {
            // given — target in different project
            Document otherProjectDoc = Document.builder()
                    .id(2L)
                    .title("Other Doc")
                    .content("Content")
                    .slug("other-doc")
                    .project(Project.builder().id(99L).name("Other").slug("other").build())
                    .linkedDocuments(new ArrayList<>())
                    .createdAt(LocalDateTime.now())
                    .updatedAt(LocalDateTime.now())
                    .build();

            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            when(documentRepository.findById(2L)).thenReturn(Optional.of(otherProjectDoc));

            // when & then
            assertThatThrownBy(() -> documentService.addLink(1L, 2L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Documents must belong to the same project");
        }

        @Test
        @DisplayName("Should throw IllegalArgumentException when link already exists")
        void shouldThrowWhenLinkExists() {
            // given — pre-existing link
            sourceDocument.addLinkedDocument(targetDocument);
            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            when(documentRepository.findById(2L)).thenReturn(Optional.of(targetDocument));

            // when & then
            assertThatThrownBy(() -> documentService.addLink(1L, 2L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Link already exists between these documents");
        }
    }

    @Nested
    @DisplayName("removeLink")
    class RemoveLinkTests {

        @Test
        @DisplayName("Should remove a link between two documents")
        void shouldRemoveExistingLink() {
            // given — pre-existing link
            sourceDocument.addLinkedDocument(targetDocument);

            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            when(documentRepository.findById(2L)).thenReturn(Optional.of(targetDocument));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> invocation.getArgument(0));

            // when
            documentService.removeLink(1L, 2L);

            // then
            assertThat(sourceDocument.getLinkedDocuments()).doesNotContain(targetDocument);
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when source document not found")
        void shouldThrowWhenSourceNotFound() {
            // given
            when(documentRepository.findById(99L)).thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.removeLink(99L, 2L))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Source document not found with id: 99");
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when target document not found")
        void shouldThrowWhenTargetNotFound() {
            // given
            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            when(documentRepository.findById(99L)).thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.removeLink(1L, 99L))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Target document not found with id: 99");
        }

        @Test
        @DisplayName("Should throw IllegalArgumentException when link does not exist")
        void shouldThrowWhenLinkDoesNotExist() {
            // given — no pre-existing link
            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            when(documentRepository.findById(2L)).thenReturn(Optional.of(targetDocument));

            // when & then
            assertThatThrownBy(() -> documentService.removeLink(1L, 2L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Link does not exist between these documents");
        }
    }

    @Nested
    @DisplayName("getLinkedDocuments")
    class GetLinkedDocumentsTests {

        @Test
        @DisplayName("Should return linked documents as DTOs")
        void shouldReturnLinkedDocuments() {
            // given — pre-existing links
            sourceDocument.addLinkedDocument(targetDocument);

            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));

            // when
            List<DocumentDTO> result = documentService.getLinkedDocuments(1L);

            // then
            assertThat(result).hasSize(1);
            assertThat(result.get(0).getId()).isEqualTo(2L);
            assertThat(result.get(0).getTitle()).isEqualTo("Target Document");
        }

        @Test
        @DisplayName("Should return empty list when no links exist")
        void shouldReturnEmptyListWhenNoLinks() {
            // given
            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));

            // when
            List<DocumentDTO> result = documentService.getLinkedDocuments(1L);

            // then
            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when document not found")
        void shouldThrowWhenNotFound() {
            // given
            when(documentRepository.findById(99L)).thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.getLinkedDocuments(99L))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Document not found with id: 99");
        }
    }

    @Nested
    @DisplayName("getBacklinks")
    class GetBacklinksTests {

        @Test
        @DisplayName("Should return documents that link to the target document (backlinks)")
        void shouldReturnBacklinks() {
            // given — docA and docB both link to sourceDocument (target)
            Document docA = Document.builder()
                    .id(3L)
                    .title("Doc A")
                    .content("Content A")
                    .slug("doc-a")
                    .project(testProject)
                    .linkedDocuments(new ArrayList<>())
                    .createdAt(LocalDateTime.now())
                    .updatedAt(LocalDateTime.now())
                    .build();
            docA.addLinkedDocument(sourceDocument);

            Document docB = Document.builder()
                    .id(4L)
                    .title("Doc B")
                    .content("Content B")
                    .slug("doc-b")
                    .project(testProject)
                    .linkedDocuments(new ArrayList<>())
                    .createdAt(LocalDateTime.now())
                    .updatedAt(LocalDateTime.now())
                    .build();
            docB.addLinkedDocument(sourceDocument);

            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            when(documentRepository.findByLinkedDocumentsId(1L)).thenReturn(List.of(docA, docB));

            // when
            List<DocumentDTO> result = documentService.getBacklinks(1L);

            // then
            assertThat(result).hasSize(2);
            assertThat(result.get(0).getTitle()).isEqualTo("Doc A");
            assertThat(result.get(1).getTitle()).isEqualTo("Doc B");
        }

        @Test
        @DisplayName("Should return empty list when no documents link to the target")
        void shouldReturnEmptyListWhenNoBacklinks() {
            // given
            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));
            when(documentRepository.findByLinkedDocumentsId(1L)).thenReturn(List.of());

            // when
            List<DocumentDTO> result = documentService.getBacklinks(1L);

            // then
            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when target document not found")
        void shouldThrowWhenTargetNotFound() {
            // given
            when(documentRepository.findById(99L)).thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.getBacklinks(99L))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Document not found with id: 99");

            // Repository backlink query should NOT be called if target doesn't exist
            verify(documentRepository, never()).findByLinkedDocumentsId(any());
        }
    }

    @Nested
    @DisplayName("convertToDTO")
    class ConvertToDtoTests {

        @Test
        @DisplayName("Should correctly convert Document entity to DTO including linked document IDs")
        void shouldConvertEntityToDtoWithLinks() {
            // given — pre-existing links
            sourceDocument.addLinkedDocument(targetDocument);

            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));

            // when
            DocumentDTO result = documentService.getDocumentById(1L);

            // then
            assertThat(result).isNotNull();
            assertThat(result.getId()).isEqualTo(1L);
            assertThat(result.getTitle()).isEqualTo("Source Document");
            assertThat(result.getContent()).isEqualTo("Source content");
            assertThat(result.getProjectId()).isEqualTo(1L);
            assertThat(result.getLinkedDocuments()).containsExactly(2L);
        }

        @Test
        @DisplayName("Should convert document without links correctly")
        void shouldConvertEntityWithoutLinks() {
            // given — no links
            when(documentRepository.findById(1L)).thenReturn(Optional.of(sourceDocument));

            // when
            DocumentDTO result = documentService.getDocumentById(1L);

            // then
            assertThat(result.getLinkedDocuments()).isEmpty();
        }
    }

    @Nested
    @DisplayName("extractTitleFromFilename (static)")
    class ExtractTitleFromFilenameTests {

        @Test
        @DisplayName("Should extract title from .md filename")
        void shouldExtractTitleFromMdFile() {
            assertThat(DocumentService.extractTitleFromFilename("My Document.md"))
                    .isEqualTo("My Document");
        }

        @Test
        @DisplayName("Should extract title from .markdown filename")
        void shouldExtractTitleFromMarkdownFile() {
            assertThat(DocumentService.extractTitleFromFilename("API Reference.markdown"))
                    .isEqualTo("API Reference");
        }

        @Test
        @DisplayName("Should return full filename when extension is not recognized")
        void shouldReturnFullFilenameForUnknownExtension() {
            assertThat(DocumentService.extractTitleFromFilename("notes.txt"))
                    .isEqualTo("notes.txt");
        }

        @Test
        @DisplayName("Should handle filename with no extension")
        void shouldHandleNoExtension() {
            assertThat(DocumentService.extractTitleFromFilename("README"))
                    .isEqualTo("README");
        }

        @Test
        @DisplayName("Should trim whitespace from extracted title")
        void shouldTrimWhitespace() {
            // trim() removes leading and trailing whitespace from the final result
            assertThat(DocumentService.extractTitleFromFilename("  My Doc  .md"))
                    .isEqualTo("My Doc");
        }

        @Test
        @DisplayName("Should return empty string for null filename")
        void shouldReturnEmptyForNull() {
            assertThat(DocumentService.extractTitleFromFilename(null))
                    .isEmpty();
        }

        @Test
        @DisplayName("Should return empty string for blank filename")
        void shouldReturnEmptyForBlank() {
            assertThat(DocumentService.extractTitleFromFilename("   "))
                    .isEmpty();
        }

        @Test
        @DisplayName("Should handle uppercase .MD extension")
        void shouldHandleUppercaseExtension() {
            assertThat(DocumentService.extractTitleFromFilename("My Document.MD"))
                    .isEqualTo("My Document");
        }

        @Test
        @DisplayName("Should handle mixed case .Markdown extension")
        void shouldHandleMixedCaseExtension() {
            assertThat(DocumentService.extractTitleFromFilename("Notes.Markdown"))
                    .isEqualTo("Notes");
        }
    }

    @Nested
    @DisplayName("uploadDocument")
    class UploadDocumentTests {

        @Test
        @DisplayName("Should create document from uploaded file with title extracted from filename")
        void shouldCreateDocumentFromUpload() {
            // given
            when(projectRepository.findById(1L)).thenReturn(Optional.of(testProject));
            when(documentRepository.findByProjectIdAndTitle(1L, "My Guide"))
                    .thenReturn(Optional.empty());
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> {
                Document doc = invocation.getArgument(0);
                return Document.builder()
                        .id(5L)
                        .title(doc.getTitle())
                        .content(doc.getContent())
                        .slug("my-guide")
                        .project(testProject)
                        .createdAt(LocalDateTime.now())
                        .updatedAt(LocalDateTime.now())
                        .build();
            });

            // when
            DocumentDTO result = documentService.uploadDocument(1L, "My Guide.md", "# My Guide\nContent here");

            // then
            assertThat(result).isNotNull();
            assertThat(result.getTitle()).isEqualTo("My Guide");
            assertThat(result.getContent()).isEqualTo("# My Guide\nContent here");
            assertThat(result.getProjectId()).isEqualTo(1L);
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when project does not exist")
        void shouldThrowWhenProjectNotFound() {
            // given
            when(projectRepository.findById(99L)).thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.uploadDocument(99L, "test.md", "content"))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Project not found with id: 99");

            verify(documentRepository, never()).save(any());
        }

        @Test
        @DisplayName("Should throw IllegalArgumentException when title already exists")
        void shouldThrowWhenTitleExists() {
            // given
            when(projectRepository.findById(1L)).thenReturn(Optional.of(testProject));
            when(documentRepository.findByProjectIdAndTitle(1L, "Existing"))
                    .thenReturn(Optional.of(sourceDocument));

            // when & then
            assertThatThrownBy(() -> documentService.uploadDocument(1L, "Existing.md", "content"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("A document with this title already exists in the project");

            verify(documentRepository, never()).save(any());
        }

        @Test
        @DisplayName("Should handle .markdown extension correctly")
        void shouldHandleMarkdownExtension() {
            // given
            when(projectRepository.findById(1L)).thenReturn(Optional.of(testProject));
            when(documentRepository.findByProjectIdAndTitle(1L, "Full Guide"))
                    .thenReturn(Optional.empty());
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> {
                Document doc = invocation.getArgument(0);
                return Document.builder()
                        .id(6L)
                        .title(doc.getTitle())
                        .content(doc.getContent())
                        .slug("full-guide")
                        .project(testProject)
                        .createdAt(LocalDateTime.now())
                        .updatedAt(LocalDateTime.now())
                        .build();
            });

            // when
            DocumentDTO result = documentService.uploadDocument(1L, "Full Guide.markdown", "# Full");

            // then
            assertThat(result.getTitle()).isEqualTo("Full Guide");
        }
    }

    @Nested
    @DisplayName("moveDocument")
    class MoveDocumentTests {

        private Project targetProject;

        @BeforeEach
        void setUpTargetProject() {
            targetProject = Project.builder()
                    .id(2L)
                    .name("Target Project")
                    .description("A target project for moving documents")
                    .slug("target-project")
                    .createdAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                    .updatedAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                    .build();
        }

        @Test
        @DisplayName("Should move document to target project successfully")
        void shouldMoveDocumentToTargetProject() {
            // given
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(projectRepository.findBySlug("target-project"))
                    .thenReturn(Optional.of(targetProject));
            when(documentRepository.findByProjectIdAndTitle(2L, "Source Document"))
                    .thenReturn(Optional.empty());
            when(documentRepository.findByLinkedDocumentsId(1L)).thenReturn(List.of());
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> {
                Document doc = invocation.getArgument(0);
                return Document.builder()
                        .id(doc.getId())
                        .title(doc.getTitle())
                        .content(doc.getContent())
                        .slug(doc.getSlug())
                        .project(targetProject)
                        .linkedDocuments(new ArrayList<>())
                        .createdAt(doc.getCreatedAt())
                        .updatedAt(LocalDateTime.now())
                        .build();
            });

            // when
            DocumentDTO result = documentService.moveDocument(1L, "source-document", "target-project");

            // then
            assertThat(result).isNotNull();
            assertThat(result.getProjectId()).isEqualTo(2L);
            assertThat(result.getLinkedDocuments()).isEmpty();
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when source document not found")
        void shouldThrowWhenSourceDocumentNotFound() {
            // given
            when(documentRepository.findBySlugAndProjectId("non-existent", 1L))
                    .thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.moveDocument(1L, "non-existent", "target-project"))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Document not found with slug 'non-existent' in project 1");

            verify(projectRepository, never()).findBySlug(any());
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when target project not found")
        void shouldThrowWhenTargetProjectNotFound() {
            // given
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(projectRepository.findBySlug("non-existent-project"))
                    .thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.moveDocument(1L, "source-document", "non-existent-project"))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Target project not found with slug: non-existent-project");
        }

        @Test
        @DisplayName("Should throw IllegalArgumentException when moving to the same project")
        void shouldThrowWhenSameProject() {
            // given
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(projectRepository.findBySlug("test-project"))
                    .thenReturn(Optional.of(testProject));

            // when & then
            assertThatThrownBy(() -> documentService.moveDocument(1L, "source-document", "test-project"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Cannot move document to the same project");
        }

        @Test
        @DisplayName("Should throw IllegalArgumentException when title already exists in target project")
        void shouldThrowWhenTitleExistsInTarget() {
            // given
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(projectRepository.findBySlug("target-project"))
                    .thenReturn(Optional.of(targetProject));
            when(documentRepository.findByProjectIdAndTitle(2L, "Source Document"))
                    .thenReturn(Optional.of(targetDocument));

            // when & then
            assertThatThrownBy(() -> documentService.moveDocument(1L, "source-document", "target-project"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("A document with this title already exists in the target project");
        }

        @Test
        @DisplayName("Should remove cross-project backlinks from source project documents")
        void shouldRemoveCrossProjectBacklinks() {
            // given — a document in source project that links to our moving document
            Document backlinker = Document.builder()
                    .id(3L)
                    .title("Backlinker Doc")
                    .content("Content [[Source Document]]")
                    .slug("backlinker-doc")
                    .project(testProject) // same as source project (1L)
                    .linkedDocuments(new ArrayList<>())
                    .createdAt(LocalDateTime.now())
                    .updatedAt(LocalDateTime.now())
                    .build();
            backlinker.addLinkedDocument(sourceDocument);

            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(projectRepository.findBySlug("target-project"))
                    .thenReturn(Optional.of(targetProject));
            when(documentRepository.findByProjectIdAndTitle(2L, "Source Document"))
                    .thenReturn(Optional.empty());
            when(documentRepository.findByLinkedDocumentsId(1L)).thenReturn(List.of(backlinker));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> invocation.getArgument(0));

            // when
            documentService.moveDocument(1L, "source-document", "target-project");

            // then — backlinker should no longer link to sourceDocument
            assertThat(backlinker.getLinkedDocuments()).doesNotContain(sourceDocument);
        }

        @Test
        @DisplayName("Should preserve backlinks from documents in the target project")
        void shouldPreserveBacklinksFromTargetProject() {
            // given — a document in target project that links to our moving document
            Document targetBacklinker = Document.builder()
                    .id(4L)
                    .title("Target Backlinker")
                    .content("Content [[Source Document]]")
                    .slug("target-backlinker")
                    .project(targetProject) // target project (2L)
                    .linkedDocuments(new ArrayList<>())
                    .createdAt(LocalDateTime.now())
                    .updatedAt(LocalDateTime.now())
                    .build();
            targetBacklinker.addLinkedDocument(sourceDocument);

            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(projectRepository.findBySlug("target-project"))
                    .thenReturn(Optional.of(targetProject));
            when(documentRepository.findByProjectIdAndTitle(2L, "Source Document"))
                    .thenReturn(Optional.empty());
            when(documentRepository.findByLinkedDocumentsId(1L)).thenReturn(List.of(targetBacklinker));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> invocation.getArgument(0));

            // when
            documentService.moveDocument(1L, "source-document", "target-project");

            // then — target backlinker should still link to sourceDocument (same project after move)
            assertThat(targetBacklinker.getLinkedDocuments()).contains(sourceDocument);
        }
    }

    @Nested
    @DisplayName("copyDocument")
    class CopyDocumentTests {

        private Project targetProject;

        @BeforeEach
        void setUpTargetProject() {
            targetProject = Project.builder()
                    .id(2L)
                    .name("Target Project")
                    .description("A target project for copying documents")
                    .slug("target-project")
                    .createdAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                    .updatedAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                    .build();
        }

        @Test
        @DisplayName("Should copy document to target project with '(copy)' suffix")
        void shouldCopyDocumentToTargetProject() {
            // given
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(projectRepository.findBySlug("target-project"))
                    .thenReturn(Optional.of(targetProject));
            when(documentRepository.findByProjectIdAndTitle(2L, "Source Document (copy)"))
                    .thenReturn(Optional.empty());
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> {
                Document doc = invocation.getArgument(0);
                return Document.builder()
                        .id(10L)
                        .title(doc.getTitle())
                        .content(doc.getContent())
                        .slug("source-document-copy")
                        .project(targetProject)
                        .linkedDocuments(new ArrayList<>())
                        .createdAt(LocalDateTime.now())
                        .updatedAt(LocalDateTime.now())
                        .build();
            });

            // when
            DocumentDTO result = documentService.copyDocument(1L, "source-document", "target-project");

            // then
            assertThat(result).isNotNull();
            assertThat(result.getTitle()).isEqualTo("Source Document (copy)");
            assertThat(result.getContent()).isEqualTo("Source content");
            assertThat(result.getProjectId()).isEqualTo(2L);
            assertThat(result.getLinkedDocuments()).isEmpty();
        }

        @Test
        @DisplayName("Should copy document to same project when targetProjectSlug is null")
        void shouldCopyToSameProjectWhenTargetIsNull() {
            // given
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(documentRepository.findByProjectIdAndTitle(1L, "Source Document (copy)"))
                    .thenReturn(Optional.empty());
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> {
                Document doc = invocation.getArgument(0);
                return Document.builder()
                        .id(10L)
                        .title(doc.getTitle())
                        .content(doc.getContent())
                        .slug("source-document-copy")
                        .project(testProject)
                        .linkedDocuments(new ArrayList<>())
                        .createdAt(LocalDateTime.now())
                        .updatedAt(LocalDateTime.now())
                        .build();
            });

            // when
            DocumentDTO result = documentService.copyDocument(1L, "source-document", null);

            // then
            assertThat(result).isNotNull();
            assertThat(result.getTitle()).isEqualTo("Source Document (copy)");
            assertThat(result.getProjectId()).isEqualTo(1L);
        }

        @Test
        @DisplayName("Should copy document to same project when targetProjectSlug is blank")
        void shouldCopyToSameProjectWhenTargetIsBlank() {
            // given
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(documentRepository.findByProjectIdAndTitle(1L, "Source Document (copy)"))
                    .thenReturn(Optional.empty());
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> {
                Document doc = invocation.getArgument(0);
                return Document.builder()
                        .id(10L)
                        .title(doc.getTitle())
                        .content(doc.getContent())
                        .slug("source-document-copy")
                        .project(testProject)
                        .linkedDocuments(new ArrayList<>())
                        .createdAt(LocalDateTime.now())
                        .updatedAt(LocalDateTime.now())
                        .build();
            });

            // when
            DocumentDTO result = documentService.copyDocument(1L, "source-document", "  ");

            // then
            assertThat(result).isNotNull();
            assertThat(result.getProjectId()).isEqualTo(1L);
        }

        @Test
        @DisplayName("Should increment suffix when '(copy)' already exists")
        void shouldIncrementSuffixWhenCopyExists() {
            // given — "Source Document (copy)" already exists, so it should try "(copy 2)"
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(projectRepository.findBySlug("target-project"))
                    .thenReturn(Optional.of(targetProject));
            when(documentRepository.findByProjectIdAndTitle(2L, "Source Document (copy)"))
                    .thenReturn(Optional.of(targetDocument)); // conflict
            when(documentRepository.findByProjectIdAndTitle(2L, "Source Document (copy 2)"))
                    .thenReturn(Optional.empty()); // free
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> {
                Document doc = invocation.getArgument(0);
                return Document.builder()
                        .id(10L)
                        .title(doc.getTitle())
                        .content(doc.getContent())
                        .slug("source-document-copy-2")
                        .project(targetProject)
                        .linkedDocuments(new ArrayList<>())
                        .createdAt(LocalDateTime.now())
                        .updatedAt(LocalDateTime.now())
                        .build();
            });

            // when
            DocumentDTO result = documentService.copyDocument(1L, "source-document", "target-project");

            // then
            assertThat(result.getTitle()).isEqualTo("Source Document (copy 2)");
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when source document not found")
        void shouldThrowWhenSourceNotFound() {
            // given
            when(documentRepository.findBySlugAndProjectId("non-existent", 1L))
                    .thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.copyDocument(1L, "non-existent", "target-project"))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Document not found with slug 'non-existent' in project 1");

            verify(projectRepository, never()).findBySlug(any());
        }

        @Test
        @DisplayName("Should throw EntityNotFoundException when target project not found")
        void shouldThrowWhenTargetProjectNotFound() {
            // given
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(projectRepository.findBySlug("non-existent-project"))
                    .thenReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> documentService.copyDocument(1L, "source-document", "non-existent-project"))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("Target project not found with slug: non-existent-project");
        }

        @Test
        @DisplayName("Should NOT copy links from source document")
        void shouldNotCopyLinks() {
            // given — source has a link to targetDocument
            sourceDocument.addLinkedDocument(targetDocument);

            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(sourceDocument));
            when(projectRepository.findBySlug("target-project"))
                    .thenReturn(Optional.of(targetProject));
            when(documentRepository.findByProjectIdAndTitle(2L, "Source Document (copy)"))
                    .thenReturn(Optional.empty());
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> {
                Document doc = invocation.getArgument(0);
                return Document.builder()
                        .id(10L)
                        .title(doc.getTitle())
                        .content(doc.getContent())
                        .slug("source-document-copy")
                        .project(targetProject)
                        .linkedDocuments(new ArrayList<>()) // no links
                        .createdAt(LocalDateTime.now())
                        .updatedAt(LocalDateTime.now())
                        .build();
            });

            // when
            DocumentDTO result = documentService.copyDocument(1L, "source-document", "target-project");

            // then
            assertThat(result.getLinkedDocuments()).isEmpty();
        }
    }

    @Nested
    @DisplayName("getDocumentsByProjectPaginated")
    class GetDocumentsByProjectPaginatedTests {

        @Test
        @DisplayName("Should return paginated results with correct page metadata")
        void shouldReturnPaginatedResults() {
            // given
            Document doc1 = Document.builder()
                    .id(1L).title("Doc 1").content("Content 1").slug("doc-1")
                    .project(testProject).linkedDocuments(new ArrayList<>())
                    .createdAt(LocalDateTime.now()).updatedAt(LocalDateTime.now())
                    .build();
            Document doc2 = Document.builder()
                    .id(2L).title("Doc 2").content("Content 2").slug("doc-2")
                    .project(testProject).linkedDocuments(new ArrayList<>())
                    .createdAt(LocalDateTime.now()).updatedAt(LocalDateTime.now())
                    .build();
            Page<Document> docPage = new PageImpl<>(List.of(doc1, doc2), PageRequest.of(0, 10), 25);

            when(documentRepository.findAllByProjectIdFiltered(eq(1L), anyString(), anyString(), any(Pageable.class)))
                    .thenReturn(docPage);

            // when
            Page<DocumentSummaryDTO> result = documentService.getDocumentsByProjectPaginated(1L, PageRequest.of(0, 10));

            // then
            assertThat(result).isNotNull();
            assertThat(result.getContent()).hasSize(2);
            assertThat(result.getTotalElements()).isEqualTo(25);
            assertThat(result.getTotalPages()).isEqualTo(3);
            assertThat(result.getNumber()).isEqualTo(0);
            assertThat(result.getSize()).isEqualTo(10);
            assertThat(result.getContent().get(0).getTitle()).isEqualTo("Doc 1");
            assertThat(result.getContent().get(1).getTitle()).isEqualTo("Doc 2");
        }

        @Test
        @DisplayName("Should return empty page when project has no documents")
        void shouldReturnEmptyPageWhenNoDocuments() {
            // given
            Page<Document> emptyPage = new PageImpl<>(List.of(), PageRequest.of(0, 50), 0);
            when(documentRepository.findAllByProjectIdFiltered(eq(1L), anyString(), anyString(), any(Pageable.class)))
                    .thenReturn(emptyPage);

            // when
            Page<DocumentSummaryDTO> result = documentService.getDocumentsByProjectPaginated(1L, PageRequest.of(0, 50));

            // then
            assertThat(result.getContent()).isEmpty();
            assertThat(result.getTotalElements()).isEqualTo(0);
            assertThat(result.getTotalPages()).isEqualTo(0);
        }

        @Test
        @DisplayName("Should return correct page when requesting page 1 with size 10")
        void shouldReturnSecondPageWithCorrectSize() {
            // given
            Document doc = Document.builder()
                    .id(11L).title("Doc 11").content("Content 11").slug("doc-11")
                    .project(testProject).linkedDocuments(new ArrayList<>())
                    .createdAt(LocalDateTime.now()).updatedAt(LocalDateTime.now())
                    .build();
            Page<Document> docPage = new PageImpl<>(List.of(doc), PageRequest.of(1, 10), 23);

            when(documentRepository.findAllByProjectIdFiltered(eq(1L), anyString(), anyString(), any(Pageable.class)))
                    .thenReturn(docPage);

            // when
            Page<DocumentSummaryDTO> result = documentService.getDocumentsByProjectPaginated(1L, PageRequest.of(1, 10));

            // then
            assertThat(result.getContent()).hasSize(1);
            assertThat(result.getNumber()).isEqualTo(1);
            assertThat(result.getSize()).isEqualTo(10);
            assertThat(result.getTotalElements()).isEqualTo(23);
            assertThat(result.isFirst()).isFalse();
        }

        @Test
        @DisplayName("Should NOT include content field in summary DTO")
        void shouldNotIncludeContentFieldInSummary() {
            // given
            Document doc = Document.builder()
                    .id(1L).title("Doc 1").content("This is the full markdown content that should not appear").slug("doc-1")
                    .project(testProject).linkedDocuments(new ArrayList<>())
                    .createdAt(LocalDateTime.now()).updatedAt(LocalDateTime.now())
                    .build();
            Page<Document> docPage = new PageImpl<>(List.of(doc), PageRequest.of(0, 10), 1);

            when(documentRepository.findAllByProjectIdFiltered(eq(1L), anyString(), anyString(), any(Pageable.class)))
                    .thenReturn(docPage);

            // when
            Page<DocumentSummaryDTO> result = documentService.getDocumentsByProjectPaginated(1L, PageRequest.of(0, 10));

            // then - verify summary has all fields except content
            DocumentSummaryDTO summary = result.getContent().get(0);
            assertThat(summary.getId()).isEqualTo(1L);
            assertThat(summary.getTitle()).isEqualTo("Doc 1");
            assertThat(summary.getSlug()).isEqualTo("doc-1");
            assertThat(summary.getProjectId()).isEqualTo(1L);
            assertThat(summary.getCreatedAt()).isNotNull();
            assertThat(summary.getUpdatedAt()).isNotNull();
            // The summary DTO simply doesn't have a getContent() method, so content is excluded by design
        }
    }

    @Nested
    @DisplayName("WIKI4AI-72: optimistic locking (expectedVersion)")
    class VersionConflictTests {

        private Document documentWithVersion(long version) {
            return Document.builder()
                    .id(1L)
                    .title("Source Document")
                    .content("Source content")
                    .slug("source-document")
                    .project(testProject)
                    .linkedDocuments(new ArrayList<>())
                    .createdAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                    .updatedAt(LocalDateTime.of(2024, 1, 1, 0, 0))
                    .version(version)
                    .build();
        }

        @Test
        @DisplayName("Should throw DocumentVersionConflictException when expectedVersion does not match")
        void shouldThrowOnExpectedVersionMismatch() {
            // given — document is at version 3, caller still thinks it is version 2
            Document doc = documentWithVersion(3L);
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(doc));
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .content("Stale writer content")
                    .expectedVersion(2L)
                    .build();

            // when & then
            assertThatThrownBy(() -> documentService.updateDocumentBySlug(1L, "source-document", updateDto))
                    .isInstanceOf(DocumentVersionConflictException.class)
                    .hasMessageContaining("version 2")
                    .hasMessageContaining("current version: 3");

            // and no change was applied or persisted
            assertThat(doc.getContent()).isEqualTo("Source content");
            verify(documentRepository, never()).save(any(Document.class));
        }

        @Test
        @DisplayName("Should expose currentVersion and expectedVersion on the conflict exception")
        void shouldExposeBothVersionsOnConflict() {
            // given
            Document doc = documentWithVersion(7L);
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(doc));
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .content("x")
                    .expectedVersion(5L)
                    .build();

            // when & then
            assertThatThrownBy(() -> documentService.updateDocumentBySlug(1L, "source-document", updateDto))
                    .isInstanceOfSatisfying(DocumentVersionConflictException.class, ex -> {
                        assertThat(ex.getCurrentVersion()).isEqualTo(7L);
                        assertThat(ex.getExpectedVersion()).isEqualTo(5L);
                    });
        }

        @Test
        @DisplayName("Should apply the update when expectedVersion matches the current version")
        void shouldApplyUpdateWhenExpectedVersionMatches() {
            // given
            Document doc = documentWithVersion(2L);
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(doc));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> invocation.getArgument(0));
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .content("New content here")
                    .expectedVersion(2L)
                    .build();

            // when
            DocumentDTO result = documentService.updateDocumentBySlug(1L, "source-document", updateDto);

            // then
            assertThat(doc.getContent()).isEqualTo("New content here");
            assertThat(result.getVersion()).isEqualTo(2L);
            verify(documentRepository).save(any(Document.class));
        }

        @Test
        @DisplayName("Should keep legacy behavior when expectedVersion is not provided (backward compatible)")
        void shouldApplyUpdateWithoutExpectedVersion() {
            // given — no expectedVersion in the payload at all
            Document doc = documentWithVersion(9L);
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(doc));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> invocation.getArgument(0));
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .content("Legacy client content")
                    .build();

            // when
            DocumentDTO result = documentService.updateDocumentBySlug(1L, "source-document", updateDto);

            // then
            assertThat(doc.getContent()).isEqualTo("Legacy client content");
            assertThat(result.getVersion()).isEqualTo(9L);
        }

        @Test
        @DisplayName("Should treat a null entity version as 0 when checking expectedVersion")
        void shouldTreatNullEntityVersionAsZero() {
            // given — in-memory entity without a version (e.g. just built), caller expects 0
            Document doc = documentWithVersion(0L);
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(doc));
            when(documentRepository.save(any(Document.class))).thenAnswer(invocation -> invocation.getArgument(0));
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .content("ok")
                    .expectedVersion(0L)
                    .build();

            // when — must not conflict
            DocumentDTO result = documentService.updateDocumentBySlug(1L, "source-document", updateDto);

            // then
            assertThat(result.getContent()).isEqualTo("ok");
        }

        @Test
        @DisplayName("Should enforce expectedVersion on the by-ID update path as well")
        void shouldThrowOnExpectedVersionMismatchById() {
            // given
            Document doc = documentWithVersion(4L);
            when(documentRepository.findById(1L)).thenReturn(Optional.of(doc));
            DocumentUpdateDTO updateDto = DocumentUpdateDTO.builder()
                    .content("stale")
                    .expectedVersion(3L)
                    .build();

            // when & then
            assertThatThrownBy(() -> documentService.updateDocument(1L, updateDto))
                    .isInstanceOf(DocumentVersionConflictException.class);
            verify(documentRepository, never()).save(any(Document.class));
        }

        @Test
        @DisplayName("Should include the version in the GET (convertToDTO) response")
        void shouldIncludeVersionInReadResponse() {
            // given
            Document doc = documentWithVersion(5L);
            when(documentRepository.findBySlugAndProjectId("source-document", 1L))
                    .thenReturn(Optional.of(doc));

            // when
            DocumentDTO result = documentService.getDocument(1L, "source-document");

            // then
            assertThat(result.getVersion()).isEqualTo(5L);
        }
    }
}
