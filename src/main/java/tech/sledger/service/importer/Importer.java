package tech.sledger.service.importer;

import static org.springframework.util.StringUtils.hasText;
import tech.sledger.model.account.Account;
import tech.sledger.model.account.CreditAccount;
import tech.sledger.model.tx.Template;
import tech.sledger.model.tx.Transaction;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

public interface Importer {
    default BigDecimal parseDecimal(String input) {
        String cleanInput = input.replaceAll(",", "");
        return hasText(cleanInput) ?
            new BigDecimal(cleanInput) : BigDecimal.ZERO;
    }

    default Template matchTemplate(String remarks, List<Template> templates) {
        String remarksLower = remarks.toLowerCase();
        // Longest reference wins, so specific templates beat generic ones they contain
        return templates.stream()
            .filter(t -> remarksLower.contains(t.getReference()))
            .max(Comparator.comparingInt(t -> t.getReference().length()))
            .orElse(
                Template.builder()
                    .remarks(toProperCase(remarks))
                    .category("")
                    .subCategory("")
                    .build()
            );
    }

    default Instant getBillingMonth(LocalDate date, CreditAccount account, String category) {
        int cycle = account.getBillingCycle();
        LocalDate localMonth = date.withDayOfMonth(1);
        long offset = account.getBillingMonthOffset();
        if (date.getDayOfMonth() < cycle) {
            offset -= 1;
        }
        if (category.equalsIgnoreCase("Credit Card Bill")) {
            offset -= 1;
        }
        return localMonth
            .plusMonths(offset)
            .withDayOfMonth(1)
            .atStartOfDay(ZoneOffset.UTC)
            .toInstant();
    }

    private String toProperCase(String s) {
        final String ACTIONABLE_DELIMITERS = " '-/";

        StringBuilder sb = new StringBuilder();
        boolean capNext = true;

        for (char c : s.trim().toCharArray()) {
            c = (capNext) ? Character.toUpperCase(c) : Character.toLowerCase(c);
            sb.append(c);
            capNext = ACTIONABLE_DELIMITERS.indexOf(c) >= 0;
        }
        // A single letter ending a word after an apostrophe is a suffix (Duke's, Stuff'd, Don't),
        // while longer words keep their capital (L'Occitane, D'Azur)
        return Pattern.compile("(?<=\\p{L})'(\\p{Lu})(?!\\p{L})")
            .matcher(sb)
            .replaceAll(m -> "'" + m.group(1).toLowerCase());
    }

    List<Transaction> process(
        Account account,
        InputStream inputStream,
        List<Template> templates
    ) throws Exception;
}
