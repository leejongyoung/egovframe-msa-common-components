package egovframework.com.ext.ops.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import egovframework.com.config.ConfigUtils;
import egovframework.com.config.EgovSearchExceptionHandler;
import egovframework.com.ext.ops.service.BoardVO;
import egovframework.com.ext.ops.service.EgovBbsSearchService;
import egovframework.com.ext.ops.service.impl.EgovBbsSearchServiceImpl;
import java.net.SocketTimeoutException;
import org.junit.jupiter.api.Test;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.ErrorResponse;
import org.opensearch.client.opensearch._types.OpenSearchException;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class EgovBbsSearchAPIControllerTest {

    @Test
    void textSearchRejectsPageZero() throws Exception {
        EgovBbsSearchService service = mock(EgovBbsSearchService.class);
        EgovBbsSearchAPIController controller = controller(service);
        BoardVO request = new BoardVO();
        request.setPageIndex(0);
        when(service.textSearch(any(BoardVO.class))).thenReturn(Page.empty());

        ResponseEntity<?> response = controller.selectBbsTextSearchList(request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verifyNoInteractions(service);
    }

    @Test
    void vectorSearchRejectsNegativePage() throws Exception {
        EgovBbsSearchService service = mock(EgovBbsSearchService.class);
        EgovBbsSearchAPIController controller = controller(service);
        BoardVO request = new BoardVO();
        request.setPageIndex(-1);
        when(service.vectorSearch(any(BoardVO.class))).thenReturn(Page.empty());

        ResponseEntity<?> response = controller.selectBbsVectorSearchList(request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verifyNoInteractions(service);
    }

    @Test
    void textSearchKeepsValidFirstPage() throws Exception {
        EgovBbsSearchService service = mock(EgovBbsSearchService.class);
        EgovBbsSearchAPIController controller = controller(service);
        when(service.textSearch(any(BoardVO.class))).thenReturn(Page.empty());

        ResponseEntity<?> response = controller.selectBbsTextSearchList(new BoardVO());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void searchTimeoutReturnsServiceUnavailable() throws Exception {
        assertUnavailable(new SocketTimeoutException("TLS handshake timed out"));
    }

    @Test
    void missingIndexReturnsServiceUnavailable() throws Exception {
        assertUnavailable(new OpenSearchException(ErrorResponse.of(r -> r.status(404)
                .error(e -> e.type("index_not_found_exception").reason("missing index")))));
    }

    private void assertUnavailable(Exception failure) throws Exception {
        OpenSearchClient client = mock(OpenSearchClient.class);
        when(client.search(any(SearchRequest.class), eq(BoardVO.class))).thenThrow(failure);
        var service = new EgovBbsSearchServiceImpl(client, mock(ConfigUtils.class));
        service.textIndexName = "articles";
        var mvc = MockMvcBuilders.standaloneSetup(controller(service))
                .setControllerAdvice(new EgovSearchExceptionHandler()).build();

        mvc.perform(post("/ext/ops/textSearchResult").param("pageIndex", "1"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.path").value("/ext/ops/textSearchResult"))
                .andExpect(jsonPath("$.message").value("서비스를 일시적으로 사용할 수 없습니다."));
    }

    private EgovBbsSearchAPIController controller(EgovBbsSearchService service) {
        EgovBbsSearchAPIController controller = new EgovBbsSearchAPIController(service);
        ReflectionTestUtils.setField(controller, "textSearchPageSize", 10);
        ReflectionTestUtils.setField(controller, "vectorSearchPageSize", 10);
        return controller;
    }
}
