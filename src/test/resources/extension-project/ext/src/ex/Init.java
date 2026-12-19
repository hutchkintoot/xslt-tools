package ex;

import net.sf.saxon.Configuration;
import net.sf.saxon.expr.XPathContext;
import net.sf.saxon.lib.ExtensionFunctionCall;
import net.sf.saxon.lib.ExtensionFunctionDefinition;
import net.sf.saxon.lib.Initializer;
import net.sf.saxon.om.Sequence;
import net.sf.saxon.om.StructuredQName;
import net.sf.saxon.trans.XPathException;
import net.sf.saxon.value.SequenceType;
import net.sf.saxon.value.StringValue;

/** Registers ex:shout($s as xs:string) as xs:string, which upper-cases its argument. */
public class Init implements Initializer {
    static final int ARITY = 1;

    @Override
    public void initialize(Configuration config) {
        config.registerExtensionFunction(new ExtensionFunctionDefinition() {
            @Override
            public StructuredQName getFunctionQName() {
                return new StructuredQName("ex", "urn:x-ex", "shout");
            }

            @Override
            public int getMinimumNumberOfArguments() {
                return ARITY;
            }

            @Override
            public int getMaximumNumberOfArguments() {
                return ARITY;
            }

            @Override
            public SequenceType[] getArgumentTypes() {
                SequenceType[] t = new SequenceType[ARITY];
                java.util.Arrays.fill(t, SequenceType.SINGLE_STRING);
                return t;
            }

            @Override
            public SequenceType getResultType(SequenceType[] suppliedArgumentTypes) {
                return SequenceType.SINGLE_STRING;
            }

            @Override
            public ExtensionFunctionCall makeCallExpression() {
                return new ExtensionFunctionCall() {
                    @Override
                    public Sequence call(XPathContext context, Sequence[] args) throws XPathException {
                        return new StringValue(args[0].head().getStringValue().toUpperCase());
                    }
                };
            }
        });
    }
}
