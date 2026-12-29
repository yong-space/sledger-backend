package tech.sledger;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.resend.services.emails.model.CreateEmailOptions;
import com.resend.services.emails.model.CreateEmailResponse;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.security.test.context.support.WithUserDetails;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.ResultActions;
import tech.sledger.model.portfolio.PortfolioSnapshot;
import tech.sledger.model.user.User;
import tech.sledger.repo.PortfolioSnapshotRepo;
import tech.sledger.service.ResendService;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

@ExtendWith(OutputCaptureExtension.class)
public class PortfolioTests extends BaseTest {
    @MockitoBean
    PortfolioSnapshotRepo portfolioSnapshotRepo;
    @Autowired
    MongoOperations mongoOps;
    @MockitoBean
    HttpClient httpClient;
    @MockitoBean
    private ResendService resendService;

    PortfolioSnapshot snapshot = PortfolioSnapshot.builder()
        .id(1L)
        .owner(User.builder().id(1L).username("basic@sledger.tech").build())
        .cash(BigDecimal.valueOf(1_000))
        .holdings(BigDecimal.valueOf(5_000))
        .time(Instant.now())
        .build();

    @BeforeEach
    public void clearSentEmails() {
        mongoOps.dropCollection("portfolioEmail");
    }

    @Test
    @WithUserDetails("basic-user@company.com")
    public void testAuthorisation() throws Exception {
        mvc.perform(get("/api/portfolio"))
            .andExpect(status().isForbidden());
    }

    @Test
    @WithUserDetails("basic-user2@company.com")
    public void getSnapshotExisting() throws Exception {
        when(portfolioSnapshotRepo.findFirstByOwner(any(User.class))).thenReturn(snapshot);

        mvc.perform(get("/api/portfolio"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.cash").value(1_000))
            .andExpect(jsonPath("$.holdings").value(5_000));
    }

    @Test
    @SuppressWarnings("unchecked")
    @WithUserDetails("basic-user2@company.com")
    public void getSnapshotWithRefresh() throws Exception {
        @SuppressWarnings("unchecked")
        HttpResponse<String> response = (HttpResponse<String>) mock(HttpResponse.class);

        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn("{ \"cash\": 1000, \"holdings\": 5000, \"fx\": 1.35 }");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
            .thenReturn(response);

        mvc.perform(get("/api/portfolio"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.cash").value(1_000))
            .andExpect(jsonPath("$.holdings").value(5_000));
    }

    @Test
    @SuppressWarnings("unchecked")
    @WithUserDetails("basic-user2@company.com")
    public void refreshSnapshotError() throws Exception {
        when(portfolioSnapshotRepo.findFirstByOwner(any(User.class))).thenReturn(snapshot);
        HttpResponse<String> response = (HttpResponse<String>) mock(HttpResponse.class);

        when(response.statusCode()).thenReturn(500);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
            .thenReturn(response);
        mvc.perform(get("/api/portfolio/refresh"))
            .andExpect(status().isInternalServerError());

        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
            .thenThrow(InterruptedException.class);
        mvc.perform(get("/api/portfolio/refresh"))
            .andExpect(status().isInternalServerError());
    }

    @Test
    @WithUserDetails("basic-user2@company.com")
    public void upstreamNotReadyIsPassedOn(CapturedOutput output) throws Exception {
        mockUpstream(503, "{ \"detail\": \"IBKR data incomplete for ABC: closePrice\" }");

        mvc.perform(get("/api/portfolio/email-snapshot"))
            .andExpect(status().isServiceUnavailable())
            .andExpect(jsonPath("$.detail").value("IBKR data incomplete for ABC: closePrice"));
        assertTrue(output.getOut().contains("IBKR data incomplete for ABC: closePrice"));
        verify(resendService, never()).send(any());
    }

    @Test
    @WithUserDetails("basic-user2@company.com")
    public void upstreamNotReadyWithoutDetail() throws Exception {
        for (String body : new String[] { "<html>unavailable</html>", "{}", "" }) {
            mockUpstream(503, body);
            mvc.perform(get("/api/portfolio/email-snapshot"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.detail").value("Failed to fetch endpoint /positions/eod"));
        }
    }

    @Test
    @WithUserDetails("basic-user2@company.com")
    public void upstreamErrorIsLoggedButNotExposed(CapturedOutput output) throws Exception {
        mockUpstream(500, "{ \"detail\": \"Traceback KeyError ticker\" }");

        mvc.perform(get("/api/portfolio/email-snapshot"))
            .andExpect(status().isInternalServerError())
            .andExpect(jsonPath("$.detail").value("Failed to fetch endpoint /positions/eod"));
        assertTrue(output.getOut().contains("Traceback KeyError ticker"));
    }

    @Test
    @SuppressWarnings("unchecked")
    @WithUserDetails("basic-user2@company.com")
    public void upstreamRequestsHaveATimeout() throws Exception {
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
            .thenThrow(new HttpTimeoutException("request timed out"));

        mvc.perform(get("/api/portfolio/email-snapshot"))
            .andExpect(status().isInternalServerError());
        ArgumentCaptor<HttpRequest> request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).send(request.capture(), any(HttpResponse.BodyHandler.class));
        assertTrue(request.getValue().timeout().isPresent());
    }

    @Test
    @WithUserDetails("basic-user2@company.com")
    public void emailIsSentOncePerSession() throws Exception {
        when(resendService.send(any())).thenReturn(new CreateEmailResponse("abc"));

        mockSession("2026-12-24");
        requestEmail().andExpect(content().string(containsString("CASH")));
        // Christmas Day: the latest session is still the 24th
        requestEmail().andExpect(content().string("Skipped: the 2026-12-24 session was already emailed"));
        mockSession("2026-12-28");
        requestEmail();
        mockSession("2026-12-24");
        requestEmail().andExpect(content().string(containsString("Skipped")));

        assertEquals(List.of("Portfolio Snapshot for 2026-12-24", "Portfolio Snapshot for 2026-12-28"), sentSubjects(2));
    }

    @Test
    @WithUserDetails("basic-user2@company.com")
    public void failedEmailCanBeRerunWithItsOwnDate() throws Exception {
        mockSession("2026-12-24");
        when(resendService.send(any())).thenThrow(new IllegalStateException("down"))
            .thenReturn(new CreateEmailResponse("abc"));

        assertThrows(Exception.class, this::requestEmail);
        requestEmail().andExpect(content().string(containsString("CASH")));

        assertEquals("Portfolio Snapshot for 2026-12-24", sentSubjects(2).getLast());
    }

    @Test
    @WithUserDetails("basic-user2@company.com")
    public void emailCanBeForced() throws Exception {
        mockSession("2026-12-24");
        when(resendService.send(any())).thenReturn(new CreateEmailResponse("abc"));

        requestEmail();
        mvc.perform(get("/api/portfolio/email-snapshot?force=true"))
            .andExpect(content().string(containsString("CASH")));

        assertEquals(2, sentSubjects(2).size());
    }

    @Test
    @WithUserDetails("basic-user2@company.com")
    public void emailWithoutSessionDateUsesToday() throws Exception {
        mockSession(null);
        when(resendService.send(any())).thenReturn(new CreateEmailResponse("abc"));

        requestEmail();
        requestEmail();

        String today = LocalDate.now(ZoneId.of("America/New_York")).toString();
        assertEquals("Portfolio Snapshot for " + today, sentSubjects(2).getLast());
    }

    private ResultActions requestEmail() throws Exception {
        return mvc.perform(get("/api/portfolio/email-snapshot")).andExpect(status().isOk());
    }

    private List<String> sentSubjects(int count) {
        ArgumentCaptor<CreateEmailOptions> emails = ArgumentCaptor.forClass(CreateEmailOptions.class);
        verify(resendService, times(count)).send(emails.capture());
        return emails.getAllValues().stream().map(CreateEmailOptions::getSubject).toList();
    }

    private static HttpHeaders sessionDate(String date) {
        return HttpHeaders.of(date == null ? Map.of() : Map.of("X-Session-Date", List.of(date)), (_, _) -> true);
    }

    @SuppressWarnings("unchecked")
    private void mockSession(String date) throws Exception {
        HttpResponse<String> response = (HttpResponse<String>) mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.headers()).thenReturn(sessionDate(date));
        when(response.body()).thenReturn("[{ \"ticker\": \"CASH\", \"name\": \"Cash\", \"mktValue\": 1 }]");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
            .thenReturn(response);
    }

    @SuppressWarnings("unchecked")
    private void mockUpstream(int status, String body) throws Exception {
        HttpResponse<String> response = (HttpResponse<String>) mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
            .thenReturn(response);
    }

    @Test
    @SuppressWarnings("unchecked")
    @WithUserDetails("basic-user2@company.com")
    public void emailSnapshot() throws Exception {
        String mockData = """
            [
            { "ticker": "CASH", "name": "Cash", "lastPrice": 0, "dailyPnl": 0, "changePercent": 0, "unrealizedPnl": 0, "unrealizedPnlPercent": 0, "mktValue": 200 },
            { "ticker": "A", "name": "A", "lastPrice": 150.00, "dailyPnl": 5.00, "changePercent": 0.03, "unrealizedPnl": 100.00, "unrealizedPnlPercent": 0.02, "mktValue": 5000.00 },
            { "ticker": "G", "name": "G", "lastPrice": 2800.00, "dailyPnl": -10.00, "changePercent": -0.004, "unrealizedPnl": -50.00, "unrealizedPnlPercent": -0.01, "mktValue": 2000.00 }
            ]
            """;
        HttpResponse<String> response = (HttpResponse<String>) mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.headers()).thenReturn(sessionDate(null));
        when(response.body()).thenReturn(mockData);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
            .thenReturn(response);
        when(resendService.send(any(CreateEmailOptions.class)))
            .thenReturn(new CreateEmailResponse("abc"));

        mvc.perform(get("/api/portfolio/email-snapshot"))
            .andExpect(status().isOk())
            .andExpect(result -> {
                String content = result.getResponse().getContentAsString();
                Elements cells = Jsoup.parse(content).selectFirst("tr.summary-row").select("td");
                assertCell(cells.get(1), "-5", null, List.of("negative"));
                assertCell(cells.get(2), "-0.1%", null, List.of("negative"));
                assertCell(cells.get(3), "50", null, List.of("positive"));
                assertCell(cells.get(4), "0.7%", null, List.of("positive"));
                assertCell(cells.get(5), "7,200", null, Collections.emptyList());
            });
    }

    @Test
    @SuppressWarnings("unchecked")
    @WithUserDetails("basic-user2@company.com")
    public void emailSnapshotEdge() throws Exception {
        String mockData = """
            [
            { "ticker": "A", "name": "A", "lastPrice": 1.00, "dailyPnl": 1.00, "changePercent": 0, "unrealizedPnl": 1.00, "unrealizedPnlPercent": 0, "mktValue": 1.00 },
            { "ticker": "CASH", "name": "Cash", "lastPrice": 0, "dailyPnl": 0, "changePercent": 0, "unrealizedPnl": 0, "unrealizedPnlPercent": 0, "mktValue": 0 }
            ]
            """;
        HttpResponse<String> response = (HttpResponse<String>) mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.headers()).thenReturn(sessionDate(null));
        when(response.body()).thenReturn(mockData);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
            .thenReturn(response);
        when(resendService.send(any(CreateEmailOptions.class)))
            .thenReturn(new CreateEmailResponse("abc"));

        mvc.perform(get("/api/portfolio/email-snapshot"))
            .andExpect(status().isOk())
            .andExpect(result -> {
                String content = result.getResponse().getContentAsString();
                Elements cells = Jsoup.parse(content).selectFirst("tr.summary-row").select("td");
                assertEquals(cells.get(2).text().trim(), "0.0%", "Cell text mismatch");
                assertEquals(cells.get(4).text().trim(), "0.0%", "Cell text mismatch");
            });
    }

    @Test
    @SuppressWarnings("unchecked")
    @WithUserDetails("basic-user2@company.com")
    public void emailSnapshotWithNullPnl() throws Exception {
        String mockData = """
            [
            { "ticker": "B", "name": "B", "lastPrice": 2.00, "dailyPnl": 1.00, "mktValue": 2.00 },
            { "ticker": "A", "name": "A", "lastPrice": 1.00, "mktValue": 1.00 },
            { "ticker": "CASH", "name": "Cash", "lastPrice": 0, "mktValue": 0 }
            ]
            """;
        HttpResponse<String> response = (HttpResponse<String>) mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.headers()).thenReturn(sessionDate(null));
        when(response.body()).thenReturn(mockData);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
            .thenReturn(response);
        when(resendService.send(any(CreateEmailOptions.class)))
            .thenReturn(new CreateEmailResponse("abc"));

        mvc.perform(get("/api/portfolio/email-snapshot"))
            .andExpect(status().isOk())
            .andExpect(result -> {
                String content = result.getResponse().getContentAsString();
                Elements cells = Jsoup.parse(content).selectFirst("tr.summary-row").select("td");
                assertCell(cells.get(1), "1", null, List.of("positive"));
                assertCell(cells.get(5), "3", null, Collections.emptyList());
            });
    }

    @Test
    @SuppressWarnings("unchecked")
    @WithUserDetails("basic-user2@company.com")
    public void emailSnapshotWithTwoNullPnl() throws Exception {
        String mockData = """
            [
            { "ticker": "A", "name": "A", "lastPrice": 1.00, "mktValue": 1.00 },
            { "ticker": "B", "name": "B", "lastPrice": 2.00, "mktValue": 2.00 },
            { "ticker": "C", "name": "C", "lastPrice": 3.00, "dailyPnl": 1.00, "unrealizedPnl": 1.00, "mktValue": 3.00 },
            { "ticker": "CASH", "name": "Cash", "lastPrice": 0, "mktValue": 0 }
            ]
            """;
        HttpResponse<String> response = (HttpResponse<String>) mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.headers()).thenReturn(sessionDate(null));
        when(response.body()).thenReturn(mockData);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
            .thenReturn(response);
        when(resendService.send(any(CreateEmailOptions.class)))
            .thenReturn(new CreateEmailResponse("abc"));

        mvc.perform(get("/api/portfolio/email-snapshot"))
            .andExpect(status().isOk())
            .andExpect(result -> {
                String content = result.getResponse().getContentAsString();
                Elements cells = Jsoup.parse(content).selectFirst("tr.summary-row").select("td");
                assertCell(cells.get(1), "1", null, List.of("positive"));
                assertCell(cells.get(5), "6", null, Collections.emptyList());
            });
    }

    private void assertCell(Element cell, String text, String colspan, List<String> classes) {
        assertEquals(text, cell.text().trim(), "Cell text mismatch");
        assertEquals(Set.copyOf(classes), cell.classNames(), "CSS classes mismatch");
    }
}
