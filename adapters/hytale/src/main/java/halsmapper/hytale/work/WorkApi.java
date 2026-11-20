package halsmapper.hytale.work;

/**
 * Whether CommandDeck's work API ({@code hledjolf.work.api}, CommandDeck 1.3 or later) is on the class path. Kept
 * apart from {@link CommandDeckRunner}, which names the API's types: checking from that class would make the JVM's
 * verifier load those types first, and fail on an older CommandDeck before the check could answer.
 */
public final class WorkApi {
    private WorkApi() {}

    public static boolean present() {
        try {
            Class.forName("hledjolf.work.api.Work", false, WorkApi.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }
}
