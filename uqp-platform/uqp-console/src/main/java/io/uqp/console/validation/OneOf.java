package io.uqp.console.validation;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.ElementType.RECORD_COMPONENT;
import static java.lang.annotation.ElementType.TYPE_USE;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

/** Validates that a non-null string belongs to a fixed set of choices. */
@Documented
@Constraint(validatedBy = OneOf.Validator.class)
@Target({FIELD, RECORD_COMPONENT, PARAMETER, TYPE_USE})
@Retention(RUNTIME)
public @interface OneOf
{
    String[] value();

    boolean ignoreCase() default true;

    String message() default "{uqp.oneOf}";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    final class Validator
            implements ConstraintValidator<OneOf, String>
    {
        private Set<String> allowed;
        private boolean ignoreCase;

        @Override
        public void initialize(OneOf annotation)
        {
            this.ignoreCase = annotation.ignoreCase();
            this.allowed = Arrays.stream(annotation.value())
                    .map(s -> ignoreCase ? s.toUpperCase(Locale.ROOT) : s)
                    .collect(Collectors.toUnmodifiableSet());
        }

        @Override
        public boolean isValid(String value, ConstraintValidatorContext context)
        {
            if (value == null) {
                return true;
            }
            String candidate = ignoreCase ? value.trim().toUpperCase(Locale.ROOT) : value.trim();
            return allowed.contains(candidate);
        }
    }
}
