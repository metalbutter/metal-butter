package dev.metalbutter.core;

/** A native call failed. {@link #code} is one of Abi.ERR_*. */
public final class MetalException extends RuntimeException {
    public final int code;

    public MetalException(int code, String message) {
        super(message);
        this.code = code;
    }

    /** Thrown by the parts of the skeleton that nobody has written yet. */
    public static MetalException notBuilt(String part) {
        return new MetalException(Abi.ERR_NOT_BUILT, part + " is not built yet");
    }
}
