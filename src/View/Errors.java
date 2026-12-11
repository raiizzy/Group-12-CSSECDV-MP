package View;

import java.awt.Component;
import javax.swing.JOptionPane;

/** Turns any failure into a non-descriptive message. Never shows exception text or stack traces. */
public final class Errors {

    public static final String GENERIC = "Something went wrong. Please try again.";
    public static final String DENIED = "You do not have permission.";

    private Errors() { }

    public static void show(Component parent, Throwable failure) {
        JOptionPane.showMessageDialog(parent, failure instanceof SecurityException ? DENIED : GENERIC);
    }
}