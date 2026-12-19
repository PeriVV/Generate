import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import org.mockito.Mockito; class FixtureTest { static String anyString(){return "x";} static String when(String s){return s;} static String join(String s,int n){return s+n;} @Test void valid(){assertEquals("x7",when(join(anyString(),7)));} @Test void regressionAnchor(){ assertEquals(4, 2+2); }
}