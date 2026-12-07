using System.IO;
using System.Windows.Media.Imaging;
using QRCoder;

namespace SanDen.Desktop.Services;

/// <summary>
/// QR-code pairing payload, shared with Android (PairingQr.kt):
///   sanden-pair:1?k=&lt;KEY&gt;&amp;h=&lt;ipv4&gt;&amp;p=&lt;port&gt;&amp;n=&lt;url-encoded name&gt;
/// The QR contains the secret key, so it is only shown when the user asks for it.
/// </summary>
public static class PairingQr
{
    public static string BuildPayload(string key, string host, int port, string deviceName)
    {
        var parts = new List<string> { "k=" + PairingAuth.NormalizeKey(key) };
        if (PairingAuth.IsAllowedPeerHost(host) && port is > 0 and <= 65535)
        {
            parts.Add("h=" + host);
            parts.Add("p=" + port);
        }
        if (!string.IsNullOrWhiteSpace(deviceName))
        {
            var name = deviceName.Length > 40 ? deviceName[..40] : deviceName;
            parts.Add("n=" + Uri.EscapeDataString(name));
        }
        return "sanden-pair:1?" + string.Join("&", parts);
    }

    public static BitmapImage RenderQr(string payload, int pixelsPerModule = 8)
    {
        using var generator = new QRCodeGenerator();
        using var data = generator.CreateQrCode(payload, QRCodeGenerator.ECCLevel.M);
        var png = new PngByteQRCode(data).GetGraphic(pixelsPerModule);
        var image = new BitmapImage();
        using (var ms = new MemoryStream(png))
        {
            image.BeginInit();
            image.CacheOption = BitmapCacheOption.OnLoad;
            image.StreamSource = ms;
            image.EndInit();
        }
        image.Freeze();
        return image;
    }
}
