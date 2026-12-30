using System;
using System.IO;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;

namespace MuseHand {
    internal static class Lan {
        internal static string[] Parse(string code) {
            var fields = code.Trim().ToLowerInvariant().Split(':');
            if (fields.Length != 5 || fields[0] != "mh1" ||
                !IPAddress.TryParse(fields[1], out var ip) || ip.ToString() != fields[1] ||
                !int.TryParse(fields[2], out var port) || port < 1024 || port > 65535 ||
                !Regex.IsMatch(fields[3], "^[a-f0-9]{32}$") || !Regex.IsMatch(fields[4], "^[a-f0-9]{32}$"))
                throw new InvalidDataException();
            var b = ip.GetAddressBytes();
            if (b.Length != 4 || !(b[0] == 10 || b[0] == 192 && b[1] == 168 ||
                b[0] == 172 && b[1] >= 16 && b[1] <= 31)) throw new InvalidDataException();
            return fields;
        }

        static string Input(CancellationToken stop) {
            Console.WriteLine("在主手机选择无线中继，输入完整 MH1 连接码（含冒号），不要输入 SDK 令牌。");
            var code = new StringBuilder();
            for (;;) {
                if (stop.WaitHandle.WaitOne(20)) stop.ThrowIfCancellationRequested();
                if (!Console.KeyAvailable) continue;
                var key = Console.ReadKey(true);
                if (key.Key == ConsoleKey.Enter) break;
                if (key.Key == ConsoleKey.Backspace && code.Length > 0) {
                    code.Length--;
                    Console.Write("\b \b");
                } else if (!Char.IsControl(key.KeyChar) && code.Length < 110) {
                    code.Append(key.KeyChar);
                    Console.Write("*");
                }
            }
            Console.WriteLine();
            return code.ToString();
        }

        internal static int Run(CancellationToken stop, Action<string> log) {
            string[] fields;
            try { fields = Parse(Input(stop)); }
            catch (InvalidDataException) { log("连接码格式无效，请重新核对。"); return 1; }
            using var tcp = new TcpClient();
            using var cancel = stop.Register(tcp.Close);
            tcp.Connect(IPAddress.Parse(fields[1]), int.Parse(fields[2]));
            using var tls = new SslStream(tcp.GetStream(), false, (sender, cert, chain, errors) => {
                if (cert == null) return false;
                using var hash = SHA256.Create();
                var pin = BitConverter.ToString(hash.ComputeHash(cert.GetRawCertData()),0,16);
                return pin.Replace("-", "").ToLowerInvariant() == fields[3];
            });
            tls.ReadTimeout = 10000;
            tls.AuthenticateAsClient("MuseHand", null, SslProtocols.Tls12, false);
            var key = Encoding.ASCII.GetBytes(fields[4]);
            tls.Write(key,0,key.Length);
            tls.Flush();
            if (!Wire.Hello(tls)) throw new InvalidDataException();
            tls.ReadTimeout = 120000;
            using var session = new Session(tls,stop,log);
            using var ble = new RadioService(session,stop,log,false,true);
            ble.Start();
            session.Ready();
            log("中继已连接，请在主手机 Muse 添加设备。");
            int result = session.Run();
            log(result == Wire.Saved ? "主手机已保存配对。" : "主手机未保存，请检查手机提示。");
            stop.WaitHandle.WaitOne(2000);
            return result == Wire.Saved ? 0 : 4;
        }
    }
}
