package app.verirun.service;

import app.verirun.dto.VerilatorOptions;
import app.verirun.exception.SecurityPolicyViolationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VerilatorOptionsValidatorTest {

    private final VerilatorOptionsValidator validator = new VerilatorOptionsValidator();

    @ParameterizedTest
    @CsvSource({"--x-assign,0", "--x-assign,1", "--x-assign,fast", "--x-assign,unique", "--x-initial,0", "--x-initial,fast", "--x-initial,unique"})
    void validate_shouldAcceptAllowlistedOptionWithItsValueInTheNextEntry(String flag, String value) {
        assertAccepted(extraFlags(flag, value));
    }

    @Test
    void validate_shouldAcceptWarningSuppressionsAlongsideOptionPairsAndIgnoreBlankEntries() {
        assertAccepted(extraFlags("-Wno-WIDTH", "", "--x-assign", " ", "fast", "-Wno-fatal"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"-f", "--Mdir", "--x-assign=fast", "-Wno-A+B"})
    void validate_shouldRejectOptionsOutsideTheAllowlist(String flag) {
        assertViolation(extraFlags(flag));
    }

    @Test
    void validate_shouldRejectAllowlistedOptionWithMissingOrUnsupportedValue() {
        assertViolation(extraFlags("--x-assign"));
        assertViolation(extraFlags("--x-assign", "random"));
        assertViolation(extraFlags("--x-initial", "1"));
        assertViolation(extraFlags("--x-assign", "--x-initial", "0"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SYNTHESIS", "_DEBUG9", "DATA=8'hFF", "OFFSET=-1", "RATIO=0.5"})
    void validate_shouldAcceptDefinesWithPlainValues(String define) {
        assertAccepted(new VerilatorOptions(null, null, null, null, null, null, null, null, null, List.of(define), null, null, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"9NAME", "NAME=", "A=1+B=2", "NAME=$c(\"id\")"})
    void validate_shouldRejectDefinesThatCouldInjectSourceOrExtraDefines(String define) {
        assertViolation(new VerilatorOptions(null, null, null, null, null, null, null, null, null, List.of(define), null, null, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"9WIDTH", "WIDTH+"})
    void validate_shouldRejectMalformedWarningNames(String warning) {
        assertViolation(new VerilatorOptions(null, null, null, null, null, null, null, null, null, null, List.of(warning), null, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"+seed=7", "+vcd+trace"})
    void validate_shouldAcceptPlusargs(String argument) {
        assertAccepted(new VerilatorOptions(null, null, null, null, null, null, null, null, null, null, null, null, List.of(argument)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"seed=7", "+", "+has space", "+verilator", "+verilator+seed+5"})
    void validate_shouldRejectArgumentsThatAreNotUserPlusargs(String argument) {
        assertViolation(new VerilatorOptions(null, null, null, null, null, null, null, null, null, null, null, null, List.of(argument)));
    }

    @Test
    void validate_shouldEnforceEntryCountAndLengthLimits() {
        assertAccepted(new VerilatorOptions(null, null, null, null, null, null, null, null, null, null, Collections.nCopies(32, "WIDTH"), null, null));
        assertViolation(new VerilatorOptions(null, null, null, null, null, null, null, null, null, null, Collections.nCopies(33, "WIDTH"), null, null));
        assertAccepted(new VerilatorOptions(null, null, null, null, null, null, null, null, null, List.of("A".repeat(128)), null, null, null));
        assertViolation(new VerilatorOptions(null, null, null, null, null, null, null, null, null, List.of("A".repeat(129)), null, null, null));
    }

    @Test
    void validate_shouldRejectIncludePathsAndOutOfRangeStructuredValues() {
        assertViolation(new VerilatorOptions(null, null, null, null, null, null, null, null, List.of("/etc"), null, null, null, null));
        assertViolation(new VerilatorOptions(null, null, null, -1, null, null, null, null, null, null, null, null, null));
        assertViolation(new VerilatorOptions(null, null, null, 11, null, null, null, null, null, null, null, null, null));
        assertViolation(new VerilatorOptions(null, null, null, null, null, null, 0, null, null, null, null, null, null));
        assertViolation(new VerilatorOptions(null, null, null, null, null, null, 17, null, null, null, null, null, null));
    }

    private VerilatorOptions extraFlags(String... flags) {
        return new VerilatorOptions(null, null, null, null, null, null, null, null, null, null, null, List.of(flags), null);
    }

    private void assertAccepted(VerilatorOptions options) {
        assertThatCode(() -> validator.validate(options)).doesNotThrowAnyException();
    }

    private void assertViolation(VerilatorOptions options) {
        assertThatThrownBy(() -> validator.validate(options)).isInstanceOf(SecurityPolicyViolationException.class);
    }
}
