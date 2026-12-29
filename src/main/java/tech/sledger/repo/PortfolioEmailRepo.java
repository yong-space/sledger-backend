package tech.sledger.repo;

import org.springframework.data.mongodb.repository.MongoRepository;
import tech.sledger.model.portfolio.PortfolioEmail;

public interface PortfolioEmailRepo extends MongoRepository<PortfolioEmail, Long> {}
