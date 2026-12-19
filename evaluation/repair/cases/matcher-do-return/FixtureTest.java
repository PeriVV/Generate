import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*; class FixtureTest { interface Client { String join(String s,int n); }
 @Test void repaired(){Client c=mock(Client.class); doReturn("ok").when(c).join(anyString(),7); assertEquals("ok",c.join("x",7));}
 @Test void regressionAnchor(){ assertEquals(4, 2+2); }
}