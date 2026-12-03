package io.uqp.console.validation;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;

import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.ElementType.RECORD_COMPONENT;
import static java.lang.annotation.ElementType.TYPE_USE;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

/** Validates a clock window {@code HH:mm-HH:mm} (may wrap past midnight, start and end must differ). Null is valid. */
@Documented
@Constraint(validatedBy = TimeWindow.Validator.class)
@Target({FIELD, RECORD_COMPONENT, PARAMETER, TYPE_USE})
@Retention(RUNTIME)
public @interface TimeWindow
{
    String message() default "{uqp.timeWindow}";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    final class Validator
            implements ConstraintValidator<TimeWindow, String>
    {
        @Override
        public boolean isValid(String value, ConstraintValidatorContext context)
        {
            return value == null || Validation.isTimeWindow(value);
        }
    }
}
