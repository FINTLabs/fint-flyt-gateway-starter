package no.novari.flyt.gateway.instance.validation.constraints

import jakarta.validation.ConstraintValidator
import jakarta.validation.ConstraintValidatorContext
import tools.jackson.core.Base64Variants

/** Accepts what file-service accepts: it decodes with Jackson's default variant, which allows line breaks. */
class Base64Validator : ConstraintValidator<ValidBase64, String> {
    override fun isValid(
        value: String?,
        context: ConstraintValidatorContext,
    ): Boolean =
        value == null ||
            runCatching { Base64Variants.getDefaultVariant().decode(value) }.isSuccess
}
