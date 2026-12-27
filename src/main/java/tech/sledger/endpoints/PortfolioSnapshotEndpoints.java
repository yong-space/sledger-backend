package tech.sledger.endpoints;

import static org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tech.sledger.model.portfolio.EmailSnapshot;
import tech.sledger.model.portfolio.PortfolioPosition;
import tech.sledger.model.portfolio.PortfolioSnapshot;
import tech.sledger.model.portfolio.PortfolioSummary;
import tech.sledger.model.user.User;
import tech.sledger.repo.PortfolioSnapshotRepo;
import tech.sledger.service.EmailService;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;

@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/portfolio")
public class PortfolioSnapshotEndpoints {
    // Allows for the portfolio service waiting up to 20s for IBKR data, on top of its other IBKR calls
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);

    @Value("${portfolio-endpoint:http://portfolio}")
    public String portfolioEndpoint;
    public final PortfolioSnapshotRepo portfolioSnapshotRepo;
    public final ObjectMapper mapper;
    public final HttpClient httpClient;
    public final EmailService emailService;

    @GetMapping
    public PortfolioSnapshot getSnapshot(Authentication auth) {
        User user = (User) auth.getPrincipal();
        PortfolioSnapshot snapshot = portfolioSnapshotRepo.findFirstByOwner(user);
        if (snapshot == null) {
            snapshot = refreshSnapshot(auth);
        }
        return snapshot;
    }

    @GetMapping("/refresh")
    public PortfolioSnapshot refreshSnapshot(Authentication auth) {
        User user = (User) auth.getPrincipal();
        PortfolioSnapshot snapshot = portfolioSnapshotRepo.findFirstByOwner(user);
        if (snapshot == null) {
            snapshot = PortfolioSnapshot.builder()
                .id(user.getId())
                .owner(user)
                .build();
        }
        PortfolioSummary portfolio = http("/summary", new TypeReference<>() {});
        snapshot.setCash(portfolio.getCash());
        snapshot.setHoldings(portfolio.getHoldings());
        snapshot.setFx(portfolio.getFx());
        snapshot.setTime(Instant.now());
        portfolioSnapshotRepo.save(snapshot);
        return snapshot;
    }

    @GetMapping(value = "/email-snapshot", produces = "text/html")
    public String emailSnapshot(Authentication auth) {
        User user = (User) auth.getPrincipal();
        EmailSnapshot snapshotData = buildSnapshotData();
        String content = emailService.compileTemplate("portfolio-snapshot", snapshotData);
        String date = LocalDate.now(ZoneId.of("America/New_York"))
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
        emailService.sendEmail(user.getUsername(), user.getDisplayName(), "Portfolio Snapshot for " + date, content);
        return content;
    }

    private EmailSnapshot buildSnapshotData() {
        List<PortfolioPosition> positions = http("/positions/eod", new TypeReference<>() {});
        positions.sort((a, b) -> {
            if ("CASH".equals(a.getTicker())) return 1;
            if ("CASH".equals(b.getTicker())) return -1;
            if (b.getDailyPnl() == null) return a.getDailyPnl() == null ? 0 : -1;
            if (a.getDailyPnl() == null) return 1;
            return b.getDailyPnl().compareTo(a.getDailyPnl());
        });

        BigDecimal dayPnl = positions.stream()
            .map(PortfolioPosition::getDailyPnl)
            .filter(Objects::nonNull)
            .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal netPnl = positions.stream()
            .map(PortfolioPosition::getUnrealizedPnl)
            .filter(Objects::nonNull)
            .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal mktValue = positions.stream()
            .map(PortfolioPosition::getMktValue)
            .filter(Objects::nonNull)
            .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal dayPnlPercent;
        if (mktValue.subtract(dayPnl).compareTo(BigDecimal.ZERO) == 0) {
            dayPnlPercent = BigDecimal.ZERO;
        } else {
            dayPnlPercent = dayPnl.multiply(BigDecimal.valueOf(100)).divide(mktValue.subtract(dayPnl), RoundingMode.HALF_EVEN);
        }
        BigDecimal netPnlPercent;
        if (mktValue.subtract(netPnl).compareTo(BigDecimal.ZERO) == 0) {
            netPnlPercent = BigDecimal.ZERO;
        } else {
            netPnlPercent = netPnl.multiply(BigDecimal.valueOf(100)).divide(mktValue.subtract(netPnl), RoundingMode.HALF_EVEN);
        }

        return EmailSnapshot.builder()
            .positions(positions)
            .positionCount(positions.size() - 1)
            .dayPnl(dayPnl)
            .dayPnlPercent(dayPnlPercent)
            .netPnl(netPnl)
            .netPnlPercent(netPnlPercent)
            .mktValue(mktValue)
            .build();
    }

    private <T> T http(String path, TypeReference<T> typeRef) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(portfolioEndpoint + path))
                .timeout(REQUEST_TIMEOUT)
                .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.error("Portfolio endpoint {} returned {}: {}", path, response.statusCode(), response.body());
                throw upstreamError(path, response);
            }
            return mapper.readValue(response.body(), typeRef);
        } catch (IOException | InterruptedException e) {
            log.error("Portfolio endpoint {} failed", path, e);
            throw new ResponseStatusException(INTERNAL_SERVER_ERROR, "Failed to fetch endpoint " + path + ": " + e);
        }
    }

    // A 503 explains which IBKR data is missing; other errors carry stack traces, which are only logged
    private ResponseStatusException upstreamError(String path, HttpResponse<String> response) {
        String message = "Failed to fetch endpoint " + path;
        if (response.statusCode() != SERVICE_UNAVAILABLE.value()) {
            return new ResponseStatusException(INTERNAL_SERVER_ERROR, message);
        }
        try {
            message = mapper.readTree(response.body()).path("detail").asString(message);
        } catch (JacksonException e) {
            log.warn("Portfolio endpoint {} returned an unreadable error", path);
        }
        return new ResponseStatusException(SERVICE_UNAVAILABLE, message);
    }
}
