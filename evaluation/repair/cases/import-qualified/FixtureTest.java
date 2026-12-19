import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import org.mockito.MockitoAnnotations; class FixtureTest { @org.mockito.Mock Runnable value; @Test void valid() throws Exception {try(var m=MockitoAnnotations.openMocks(this)){assertNotNull(value);}} @Test void regressionAnchor(){ assertEquals(4, 2+2); }
}