package app.verirun.service;

import app.verirun.exception.SecurityPolicyViolationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VerilogSanitizerServiceTest {

    private final VerilogSanitizerService sanitizer = new VerilogSanitizerService();

    @TempDir
    Path tempDir;

    @ParameterizedTest
    @ValueSource(strings = {
            "import \"DPI-C\" function int native_call();",
            "export \"DPI-C\" function native_call;",
            "import /* note */ \"DPI\" function int legacy_call();",
            "initial $c(\"system(\\\"id\\\");\");",
            "initial $c32(\"native\");",
            "initial $cpure(\"native\");",
            "`systemc_class_name Native",
            "`verilator_config"
    })
    void sanitize_shouldRejectNativeCodeConstructs(String code) {
        assertViolation(code);
    }

    @ParameterizedTest
    @ValueSource(strings = {"`include \"host.sv\"", "initial $system(\"id\");"})
    void sanitize_shouldRejectExistingRestrictionsWithThePolicyException(String code) {
        assertViolation(code);
    }

    @Test
    void sanitize_shouldIgnoreConstructsInsideCommentsAndStrings() {
        String code = """
                // import "DPI-C" function int native_call(); $c32("native"); `systemc_header
                /* export "DPI-C" function native_call; $cpure("native"); `verilator_config */
                module safe;
                  string text = "import \\"DPI-C\\" $c `systemc_interface";
                endmodule
                """;

        assertThatCode(() -> sanitizer.sanitize(code)).doesNotThrowAnyException();
    }

    @Test
    void sanitize_shouldAllowOrdinaryConstructsWithSimilarNames() {
        String code = """
                import pkg::*;
                module safe;
                  int width = $clog2(16);
                  initial begin
                    if (!$cast(width, 3)) $display("%0d", $countones(width));
                  end
                endmodule
                """;

        assertThatCode(() -> sanitizer.sanitize(code)).doesNotThrowAnyException();
    }

    @Test
    void sanitizeFile_shouldApplyTheSameRulesToAFileOnDisk() throws IOException {
        Path safe = Files.writeString(tempDir.resolve("safe.sv"), "module safe; endmodule");
        Path unsafe = Files.writeString(tempDir.resolve("unsafe.sv"), "module unsafe; initial $c(\"native\"); endmodule");

        assertThatCode(() -> sanitizer.sanitizeFile(safe)).doesNotThrowAnyException();
        assertThatThrownBy(() -> sanitizer.sanitizeFile(unsafe)).isInstanceOf(SecurityPolicyViolationException.class);
    }

    private void assertViolation(String code) {
        assertThatThrownBy(() -> sanitizer.sanitize(code)).isInstanceOf(SecurityPolicyViolationException.class);
    }
}
