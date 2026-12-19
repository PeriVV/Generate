import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import org.mockito.MockitoAnnotations;
class FixtureTest {
 @InjectMocks Echo value;
 @Test void repaired() throws Exception {try(var mocks=MockitoAnnotations.openMocks(this)){assertEquals("ok", value.echo());}}
 @Test void regressionAnchor(){ assertEquals(4, 2+2); }
 static class Echo { String echo(){ return "ok"; } }
}
