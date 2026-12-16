package android.net;

import android.os.Parcel;
import java.util.Collections;
import java.util.List;

/** JVM-only URI fixture: mockable android.jar Uri.parse returns null. */
public final class TestUri extends Uri {
    public TestUri() { super(); }
    public boolean isHierarchical() { return true; }
    public boolean isRelative() { return false; }
    public String getScheme() { return "content"; }
    public String getSchemeSpecificPart() { return "//fixture/data"; }
    public String getEncodedSchemeSpecificPart() { return getSchemeSpecificPart(); }
    public String getAuthority() { return "fixture"; }
    public String getEncodedAuthority() { return "fixture"; }
    public String getUserInfo() { return null; }
    public String getEncodedUserInfo() { return null; }
    public String getHost() { return "fixture"; }
    public int getPort() { return -1; }
    public String getPath() { return "/data"; }
    public String getEncodedPath() { return "/data"; }
    public String getQuery() { return null; }
    public String getEncodedQuery() { return null; }
    public String getFragment() { return null; }
    public String getEncodedFragment() { return null; }
    public List<String> getPathSegments() { return Collections.singletonList("data"); }
    public String getLastPathSegment() { return "data"; }
    public String toString() { return "content://fixture/data"; }
    public Uri.Builder buildUpon() { return null; }
    public int describeContents() { return 0; }
    public void writeToParcel(Parcel parcel, int flags) {}
}
