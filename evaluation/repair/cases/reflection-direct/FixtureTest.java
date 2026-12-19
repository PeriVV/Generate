import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.lang.reflect.Method; import java.lang.reflect.InvocationTargetException; class FixtureTest { static class Subject { public void fail(){throw new IllegalArgumentException("expected");} }
 @Test void valid(){assertThrows(IllegalArgumentException.class,()->new Subject().fail());} @Test void regressionAnchor(){ assertEquals(4, 2+2); }
}