package tech.sledger.config;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import java.math.BigDecimal;

/**
 * Writes a BigDecimal without the 2 dp rounding JacksonConfig applies to money,
 * for values such as CPF allocation ratios that need more precision.
 */
public class FullPrecisionSerializer extends ValueSerializer<BigDecimal> {
    @Override
    public void serialize(BigDecimal value, JsonGenerator gen, SerializationContext ctxt) throws JacksonException {
        gen.writeNumber(value.stripTrailingZeros().toPlainString());
    }
}
