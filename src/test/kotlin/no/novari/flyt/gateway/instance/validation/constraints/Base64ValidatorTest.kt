package no.novari.flyt.gateway.instance.validation.constraints

import jakarta.validation.ConstraintValidatorContext
import no.novari.flyt.gateway.instance.validation.constraints.Base64Validator
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.mock

class Base64ValidatorTest {
    private val validator = Base64Validator()

    private val context: ConstraintValidatorContext = mock()

    @Nested
    @DisplayName("Permissive cases that should be valid")
    inner class ValidCases {
        @Test
        fun `null value should be valid`() {
            assertTrue(validator.isValid(null, context))
        }

        @Test
        fun `empty value should be valid`() {
            assertTrue(validator.isValid("", context))
        }

        @ParameterizedTest
        @DisplayName("base64 strings with optional padding are valid")
        @ValueSource(
            strings = [
                // no padding
                "AAAA",
                // single padding
                "AAA=",
                // double padding
                "AA==",
                // "Man"
                "TWFu",
                // contains letters, digits, '+' and '/'
                "YWJjMTIzKysvLy8=",
                // long string
                "QUJDZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXo=",
                // length not divisible by 4 but commonly allowed when padding omitted
                "QUJj",
                // line breaks between groups, as file-service's Jackson decoder accepts
                "QUJD\r\nZGVm\r\nZw==",
                "QUJD\nZGVm\n",
                "  QUJD ZGVm\t",
            ],
        )
        fun validValues(value: String) {
            assertTrue(validator.isValid(value, context), "Expected valid for '$value'")
        }
    }

    @Nested
    @DisplayName("Cases that should be invalid")
    inner class InvalidCases {
        @ParameterizedTest
        @DisplayName("strings with whitespace or illegal characters are invalid")
        @ValueSource(
            strings = [
                // space inside
                "AA A",
                // tab inside
                "AA\tA",
                // newline inside
                "AA\nA",
                // hyphen isn't allowed in standard base64
                "AA-A",
                // three padding characters
                "A===",
                // non-ascii
                "ÅA==",
                // illegal symbols
                "@@@=",
                // line break inside a group
                "QU\r\nJD",
                // missing padding
                "QUJDZ",
                "QUJDZg",
                // padding in the first half of a group
                "=AAA",
                "A=AA",
                // a character after a single padding
                "AA=A",
            ],
        )
        fun invalidValues(value: String) {
            assertFalse(validator.isValid(value, context), "Expected invalid for '$value'")
        }
    }
}
