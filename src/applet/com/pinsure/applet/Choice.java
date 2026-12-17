package com.pinsure.applet;

/** One entry of a combo box: the value sent to the server and the label shown to the user. */
public final class Choice {
    private final String value;
    private final String label;

    public Choice(String value, String label) {
        this.value = value == null ? "" : value;
        this.label = label == null ? this.value : label;
    }

    public String value() {
        return value;
    }

    public String label() {
        return label;
    }

    @Override
    public String toString() {
        return label;
    }
}
