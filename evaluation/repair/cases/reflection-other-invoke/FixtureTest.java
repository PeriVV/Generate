import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class FixtureTest { static class Invoker {void invoke(Object x){throw new IllegalArgumentException("expected");}} @Test void valid(){Invoker method=new Invoker(); assertThrows(IllegalArgumentException.class,()->method.invoke(this));} @Test void regressionAnchor(){ assertEquals(4, 2+2); }
}