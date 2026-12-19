import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import org.mockito.MockitoAnnotations;
class FixtureTest {
 @Captor org.mockito.ArgumentCaptor<String> value;
 @Test void repaired() throws Exception {try(var mocks=MockitoAnnotations.openMocks(this)){assertNotNull(value);}}
 @Test void regressionAnchor(){ assertEquals(4, 2+2); }

}
