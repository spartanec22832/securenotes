package android.net;

import android.os.Parcel;
import java.util.Collections;
import java.util.List;

/**
 * Minimal JVM-test Uri subclass using the package-private {@link Uri} constructor.
 */
public final class TestUri extends Uri {
    private final String value;

    private TestUri(String value) {
        this.value = value;
    }

    public static Uri of(String value) {
        return new TestUri(value);
    }

    @Override
    public boolean isHierarchical() {
        return true;
    }

    @Override
    public boolean isRelative() {
        return false;
    }

    @Override
    public String getScheme() {
        int idx = value.indexOf(':');
        return idx > 0 ? value.substring(0, idx) : null;
    }

    @Override
    public String getSchemeSpecificPart() {
        return value;
    }

    @Override
    public String getEncodedSchemeSpecificPart() {
        return value;
    }

    @Override
    public String getAuthority() {
        return null;
    }

    @Override
    public String getEncodedAuthority() {
        return null;
    }

    @Override
    public String getUserInfo() {
        return null;
    }

    @Override
    public String getEncodedUserInfo() {
        return null;
    }

    @Override
    public String getHost() {
        return null;
    }

    @Override
    public int getPort() {
        return -1;
    }

    @Override
    public String getPath() {
        return value;
    }

    @Override
    public String getEncodedPath() {
        return value;
    }

    @Override
    public String getQuery() {
        return null;
    }

    @Override
    public String getEncodedQuery() {
        return null;
    }

    @Override
    public String getFragment() {
        return null;
    }

    @Override
    public String getEncodedFragment() {
        return null;
    }

    @Override
    public List<String> getPathSegments() {
        return Collections.emptyList();
    }

    @Override
    public String getLastPathSegment() {
        return null;
    }

    @Override
    public String toString() {
        return value;
    }

    @Override
    public Builder buildUpon() {
        throw new UnsupportedOperationException("Not used in JVM unit tests");
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        // Not used in JVM unit tests.
    }
}
