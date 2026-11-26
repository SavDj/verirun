package app.verirun.exception;

public class SecurityPolicyViolationException extends RuntimeException {
    public SecurityPolicyViolationException(String message) {
        super(message);
    }
}
