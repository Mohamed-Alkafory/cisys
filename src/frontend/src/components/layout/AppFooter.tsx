/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

/** The version and commit the server was built from; only admins are sent it. */
export interface BuildInfo {
  version?: string | null;
  commit?: string | null;
}

interface AppFooterProps {
  className?: string;
  buildInfo?: BuildInfo | null;
}

export default function AppFooter({ className, buildInfo }: AppFooterProps) {
  const details = [buildInfo?.version, buildInfo?.commit].filter(Boolean);
  return (
    <footer
      className={
        className ||
        "mt-auto bg-[var(--header-bg)] text-[var(--header-text)] text-center py-2.5 px-5 font-semibold"
      }
    >
      Copyright © {new Date().getFullYear()} Powered by{" "}
      <a
        href="https://github.com/mnemosyne-systems/cisys"
        target="_blank"
        rel="noreferrer"
        className="text-[var(--header-text)] hover:underline"
      >
        cisys
      </a>
      {details.length > 0 && ` ${details.join(" ")}`}
    </footer>
  );
}
