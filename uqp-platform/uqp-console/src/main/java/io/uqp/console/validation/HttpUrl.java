package io.uqp.console.validation;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.net.URI;
import java.util.Locale;

import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.ElementType.RECORD_COMPONENT;
import static java.lang.annotation.ElementType.TYPE_USE;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

/** Validates an {@code http://} or {@code https://} URL with a host. Null is valid. */
@Documented
@Constraint(validatedBy = HttpUrl.Validator.class)
@Target({FIELD, RECORD_COMPONENT, PARAMETER, TYPE_USE})
@Retention(RUNTIME)
public @interface HttpUrl
{
    String message() default "{uqp.httpUrl}";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    final class Validator
            implements ConstraintValidator<HttpUrl, String>
    {
        @Override
        public boolean isValid(String value, ConstraintValidatorContext context)
        {
            if (value == null) {
                return true;
            }
            try {
                URI uri = URI.create(value);
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                return (scheme.equals("http") || scheme.equals("https")) && uri.getHost() != null;
            }
            catch (IllegalArgumentException e) {
                return false;
            }
        }
    }
}
