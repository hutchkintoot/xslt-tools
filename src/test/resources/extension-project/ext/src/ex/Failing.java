package ex;

import net.sf.saxon.Configuration;
import net.sf.saxon.lib.Initializer;

/** An initializer that fails. */
public class Failing implements Initializer {
    @Override
    public void initialize(Configuration config) {
        throw new IllegalStateException("no licence for shouting");
    }
}
