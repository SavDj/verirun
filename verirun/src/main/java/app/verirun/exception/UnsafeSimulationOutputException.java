package app.verirun.exception;

public class UnsafeSimulationOutputException extends RuntimeException {

    public UnsafeSimulationOutputException() {
        super("Unsafe simulation output was rejected");
    }

    public UnsafeSimulationOutputException(Throwable cause) {
        super("Unsafe simulation output was rejected", cause);
    }
}
