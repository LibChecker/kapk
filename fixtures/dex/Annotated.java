package dev.kapk.fixture;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
@interface Marker {
    String value();
}

enum Mode { ONE, TWO }

@Retention(RetentionPolicy.RUNTIME)
@interface Details {
    byte small();
    short signed();
    char letter();
    long wide();
    float ratio();
    double real();
    boolean flag();
    Class<?> type();
    Marker nested();
    Mode choice();
}

@Details(small = -3, signed = -32000, letter = '漢', wide = -9876543210L,
    ratio = 1.5f, real = -9.125, flag = true, type = String[].class,
    nested = @Marker("nested"), choice = Mode.TWO)
public final class Annotated {
    @Marker("field") public int field;

    @Marker("method")
    public String greet(@Marker("argument") String name) {
        return name;
    }

    public static final String LONG = "~~R8" +
        "0000000000000000000000000000000000000000000000000000000000000000000000000000000000";
    public static final String FIRST = "~~R8{\"version\":\"8.9.0\"}";
    public static final String SECOND = "~~R8{\"version\":\"9.1.0\"}";
}
