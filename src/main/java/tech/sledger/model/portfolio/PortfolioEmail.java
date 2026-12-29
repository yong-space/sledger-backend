package tech.sledger.model.portfolio;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class PortfolioEmail {
    @Id
    private long userId;
    // ISO date of the last trading session emailed, kept as text so that time zones cannot shift it
    private String session;
}
