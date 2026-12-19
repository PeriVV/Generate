import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import org.mockito.Mockito; class FixtureTest { @interface Mock {} @Mock String value="own"; @Test void valid(){assertEquals("own",value);} @Test void regressionAnchor(){ assertEquals(4, 2+2); }
}